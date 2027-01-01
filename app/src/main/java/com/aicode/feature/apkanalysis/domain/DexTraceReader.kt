package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.dexbacked.DexBackedClassDef
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile.OptionalIndexedSection
import com.android.tools.smali.dexlib2.dexbacked.DexBackedMethod
import com.android.tools.smali.dexlib2.dexbacked.DexBackedMethodImplementation
import com.android.tools.smali.dexlib2.dexbacked.DexBuffer
import com.android.tools.smali.dexlib2.dexbacked.DexReader
import com.android.tools.smali.dexlib2.dexbacked.raw.HeaderItem
import com.android.tools.smali.dexlib2.dexbacked.raw.ItemType
import com.android.tools.smali.dexlib2.dexbacked.raw.MapItem
import java.nio.ByteBuffer

private class TraceBuffer(val data: ByteBuffer) : DexBuffer(ByteArray(0)) {
    override fun readByte(offset: Int) = data[offset].toInt()
    override fun readUbyte(offset: Int) = readByte(offset) and 0xff
    override fun readShort(offset: Int) = data.getShort(offset).toInt()
    override fun readUshort(offset: Int) = readShort(offset) and 0xffff
    override fun readInt(offset: Int) = data.getInt(offset)
    override fun readLong(offset: Int) = data.getLong(offset)
    override fun readSmallUint(offset: Int) = readInt(offset).takeIf { it >= 0 } ?: throw InvalidApk()
    override fun readOptionalUint(offset: Int) = readInt(offset).takeIf { it >= -1 } ?: throw InvalidApk()
    override fun readByteRange(offset: Int, length: Int): ByteArray = throw FlowStop("unsupported_trace_read")
    override fun readerAt(offset: Int) = TraceReader(this, offset)
}

private class TraceReader(source: TraceBuffer, start: Int) : DexReader<TraceBuffer>(source, start) {
    override fun readLargeUleb128(): Int {
        val (value, next) = readMethodUleb(dexBuf.data, offset, dexBuf.data.limit()) ?: throw InvalidApk()
        offset = next
        return value.toInt()
    }

    override fun readSmallUleb128() = readLargeUleb128().takeIf { it >= 0 } ?: throw InvalidApk()
    override fun readString(length: Int): String = throw FlowStop("unsupported_trace_read")
    override fun peekStringLength(length: Int): Int = throw FlowStop("unsupported_trace_read")

    override fun readSleb128(): Int {
        val (value, next) = readMethodSleb(dexBuf.data, offset, dexBuf.data.limit()) ?: throw InvalidApk()
        offset = next
        return value.toInt()
    }
}

private class TraceText(
    override val size: Int, private val start: Int, private val resolve: (Long) -> String,
) : OptionalIndexedSection<String>() {
    override fun get(index: Int) = resolve(index.toLong())
    override fun getOptional(index: Int) = if (index == -1) null else get(index)
    override fun getOffset(index: Int): Int {
        if (index !in 0 until size) throw InvalidApk()
        return start + 4 * index
    }
}

private class TraceDex(table: DexMethodTable) : DexBackedDexFile(null, ByteArray(HeaderItem.ITEM_SIZE).also {
    table.bytes.duplicate().apply { position(0); get(it) }
}) {
    private val source = TraceBuffer(table.bytes.asReadOnlyBuffer().order(table.bytes.order()).apply {
        limit(table.dataEnd.toInt())
    })
    private val strings = TraceText(table.header.strings, table.bytes.getInt(HeaderItem.STRING_START_OFFSET)) { id ->
        table.dexString(id) ?: throw if (table.exhausted) FlowStop("trace_string_limit") else InvalidApk()
    }
    private val types = TraceText(table.header.types, table.bytes.getInt(HeaderItem.TYPE_START_OFFSET)) { id ->
        val type = table.typeDescriptor(id) ?: throw if (table.exhausted) FlowStop("trace_string_limit") else InvalidApk()
        if (methodDescriptorToName(type) == null) throw InvalidApk()
        type
    }

    override fun getBuffer(): DexBuffer = source
    override fun getDataBuffer(): DexBuffer = source
    override fun getStringSection(): OptionalIndexedSection<String> = strings
    override fun getTypeSection(): OptionalIndexedSection<String> = types

    override fun getMapItemForSection(itemType: Int): MapItem? {
        if (itemType != ItemType.HIDDENAPI_CLASS_DATA_ITEM) throw FlowStop("unsupported_trace_reference")
        return null
    }
}

internal class DexTraceReader(
    val table: DexMethodTable, private val checkpoint: () -> Unit,
) {
    private val codeRange: IntRange
    private val dex: TraceDex

    init {
        val data = table.bytes
        val end = table.dataEnd.toInt()
        val header = table.header
        if (header.strings > 524_288 || header.fields > 65_536) throw ApkLimitExceeded()
        validateDexStrings(data, header, data.limit(), checkpoint)
        table.chargeStringTerminator = true
        val protos = data.getInt(HeaderItem.PROTO_START_OFFSET)
        repeat(table.protosCount) { i ->
            if (i % 512 == 0) checkpoint()
            val offset = data.getInt(protos + i * 12 + 8)
            if (offset == 0) return@repeat
            if (offset % 4 != 0 || offset < table.dataStart || offset > end - 4) throw InvalidApk()
            val count = data.getInt(offset)
            if (count !in 0..(end - offset - 4) / 2) throw InvalidApk()
            if (count > 512) throw FlowStop("trace_signature_limit")
        }
        val map = data.getInt(HeaderItem.MAP_OFFSET)
        val count = data.getInt(map)
        if (count !in 2..64 || count > (end - map - 4) / 12) throw InvalidApk()
        val kinds = hashSetOf<Int>()
        var previous = -1
        var start = end
        var limit = end
        repeat(count) { i ->
            val at = map + 4 + i * 12
            val kind = data.getShort(at).toInt() and 0xffff
            val offset = data.getInt(at + 8)
            if (offset <= previous || offset >= end || !kinds.add(kind) || data.getInt(at + 4) <= 0) throw InvalidApk()
            if (kind >= ItemType.MAP_LIST && offset < table.dataStart) throw InvalidApk()
            if (kind == ItemType.HIDDENAPI_CLASS_DATA_ITEM) throw FlowStop("unsupported_trace_map")
            if (kind == ItemType.MAP_LIST && offset != map) throw InvalidApk()
            if (kind == ItemType.CODE_ITEM) start = offset else if (offset > start && limit == end) limit = offset
            previous = offset
        }
        if (ItemType.HEADER_ITEM !in kinds || ItemType.MAP_LIST !in kinds || start % 4 != 0) throw InvalidApk()
        codeRange = start until limit
        dex = TraceDex(table)
    }

    fun read(
        location: ValueLocation, position: DexMethodTable.MethodPosition, offset: Int,
        chargeHandlers: (Int) -> Boolean, chargeUnits: (Int) -> Unit,
    ): DexBackedMethodImplementation {
        if (position.codeOffset != offset) throw FlowStop("mismatched_code_offset")
        if (offset == 0) throw FlowStop("missing_code")
        if (offset !in codeRange) throw FlowStop("invalid_code_offset")
        val code = table.codeItem(offset, checkpoint, codeRange.last + 1, chargeHandlers) ?: throw FlowStop("invalid_code")
        if (code.size == 0) throw FlowStop("missing_code")
        if (code.size > 32_768 || code.tries > 1024) throw FlowStop("trace_code_limit")
        chargeUnits(code.size)
        val cls = DexBackedClassDef(dex, position.classOffset, 0)
        val method = DexBackedMethod(dex, dex.dataBuffer.readerAt(position.start), cls, position.previous, 0)
        if (method.methodIndex != location.index || cls.type != location.key.owner.dexDescriptor() ||
            method.codeKey(location.key.owner) != location.key) throw InvalidApk()
        val body = method.implementation ?: throw FlowStop("missing_code")
        if (body.instructionsSize != code.size || body.registerCount != code.registers) throw InvalidApk()
        var pc = 0
        var steps = 0
        while (pc < code.size) {
            if (steps++ % 256 == 0) checkpoint()
            val first = code.word(pc)
            val width = dexItemWidth(pc, code.size, table.header.version, first, code::word)
            if (width == 0) throw FlowStop("unknown_opcode", pc)
            val op = first and 255
            when (dexOpcode(op, table.header.version)?.pool) {
                DexPool.STRING -> {
                    val id = code.word(pc + 1) or (if (op == 0x1b) code.word(pc + 2) shl 16 else 0)
                    if (id !in 0 until table.header.strings) throw InvalidApk()
                }
                DexPool.TYPE -> if (code.word(pc + 1) >= table.header.types) throw InvalidApk()
                DexPool.METHOD -> {
                    if (code.word(pc + 1) >= table.header.methods) throw InvalidApk()
                    if (op >= 0xfa && code.word(pc + 3) >= table.protosCount) throw InvalidApk()
                }
                DexPool.FIELD -> if (code.word(pc + 1) >= table.header.fields) throw InvalidApk()
                DexPool.PROTO -> if (code.word(pc + 1) >= table.protosCount) throw InvalidApk()
                DexPool.CALL_SITE -> throw FlowStop("unresolved_invoke_custom", pc)
                DexPool.METHOD_HANDLE -> throw FlowStop("unresolved_method_handle", pc)
                null -> Unit
            }
            pc += width
        }
        return body
    }
}
