package com.aicode.feature.apkanalysis.domain

import java.io.DataOutputStream
import java.nio.ByteBuffer

internal const val DEX_INDEX_LIMIT = 32 * 1024 * 1024
private const val INDEX_FOOTER = 8 * 4
private const val MAX_SITES = 1_200_000
private const val MAX_INSTRUCTIONS = 12_000_000
private const val BAD_CLASSES = 1
private const val BAD_MEMBERS = 2
private const val BAD_CODE = 4
private const val BAD_STRINGS = 8

// Names and descriptors precede the DEX-local method offset table. Call sites can then
// refer to methods by ID without duplicating names or retaining the original bytecode.
internal fun writeDexIndex(input: ByteBuffer, out: DataOutputStream, checkpoint: () -> Unit) {
    val table = DexMethodTable.open(input, DexMethodBudget(charsRemaining = 8_000_000), checkpoint) ?: throw InvalidApk()
    val header = table.header
    if (header.fields > 65_536 || header.strings > 524_288) throw ApkLimitExceeded()
    val data = table.bytes
    val fields = BooleanArray(header.fields)
    val definitions = table.collectDefinitions(withCode = true, definedFields = fields)
    var problems = if (definitions.complete) 0 else BAD_MEMBERS or BAD_CODE
    fun u16(at: Int) = data.getShort(at).toInt() and 0xffff
    fun checkSize() {
        if (out.size() > DEX_INDEX_LIMIT - INDEX_FOOTER - 8) throw ApkLimitExceeded()
    }
    fun inlineText(value: String) {
        val encoded = value.toByteArray()
        out.writeInt(encoded.size)
        out.write(encoded)
        checkSize()
    }
    // Repeated names use a negative reference to the first inline record. Limit expanded work too.
    val names = HashMap<String, Int>()
    var expanded = 24_000_000
    fun text(value: String) {
        expanded -= value.length
        if (expanded < 0) throw ApkLimitExceeded()
        val previous = names[value]
        if (previous != null) out.writeInt(previous.inv()) else {
            if (names.size < 100_000) names[value] = out.size()
            inlineText(value)
        }
    }
    fun type(index: Int): String? = table.typeName(index.toLong())?.takeIf { it.length <= 512 }
    fun name(index: Int): String? = table.dexString(index.toLong())?.takeIf {
        it.length in 1..512 && it.none(Char::isISOControl)
    }
    fun relation(owner: String, parent: String?, isInterface: Boolean) {
        text(owner)
        text(parent.orEmpty())
        out.writeBoolean(isInterface)
    }
    var interfaceBudget = 200_000
    val classStart = out.size()
    repeat(header.classes) { i ->
        if (i % 128 == 0) checkpoint()
        val at = data.getInt(100) + i * 32
        val owner = type(data.getInt(at))
        if (owner == null) {
            problems = problems or BAD_CLASSES
            return@repeat
        }
        val base = data.getInt(at + 8)
        val parent = if (base == -1) null else type(base)
        if (base != -1 && parent == null) problems = problems or BAD_CLASSES
        relation(owner, parent, false)
        val offset = data.getInt(at + 12)
        if (offset != 0) {
            if (offset % 4 != 0 || offset < table.dataStart || offset > table.dataEnd - 4) throw InvalidApk()
            val count = data.getInt(offset)
            if (count !in 0..(table.dataEnd.toInt() - offset - 4) / 2) throw InvalidApk()
            interfaceBudget -= count
            if (interfaceBudget < 0) throw ApkLimitExceeded()
            for (n in 0 until count) {
                if (n % 256 == 0) checkpoint()
                val iface = type(u16(offset + 4 + n * 2))
                if (iface == null) problems = problems or BAD_CLASSES else relation(owner, iface, true)
            }
        }
    }
    val fieldStart = out.size()
    val fieldOffsets = IntArray(header.fields) { -1 }
    for (id in fields.indices) {
        if (id % 256 == 0) checkpoint()
        val at = data.getInt(84) + id * 8
        val owner = type(u16(at))
        val member = name(data.getInt(at + 4))
        val descriptor = table.typeDescriptor(u16(at + 2).toLong())
        if (owner == null || member == null || descriptor == null || descriptor.length > 512 ||
            descriptor == "V" || type(u16(at + 2)) == null) {
            problems = problems or BAD_MEMBERS
            continue
        }
        out.writeBoolean(fields[id])
        fieldOffsets[id] = out.size()
        out.writeInt(owner.hashCode())
        text(owner)
        text(member)
        text(descriptor)
    }
    val methodStart = out.size()
    val offsets = IntArray(header.methods) { -1 }
    val protos = arrayOfNulls<String>(table.protosCount)
    table.parameterBudget = 500_000
    var protoChars = 4_000_000
    for (id in offsets.indices) {
        if (id % 256 == 0) checkpoint()
        val at = data.getInt(92) + id * 8
        val owner = type(u16(at))
        val member = name(data.getInt(at + 4))
        val proto = u16(at + 2)
        val descriptor = protos.getOrNull(proto) ?: table.protoSignature(proto.toLong(), raw = true)?.also {
            protoChars -= it.length
            if (protoChars < 0) throw ApkLimitExceeded()
            protos[proto] = it
        }
        if (owner == null || member == null || descriptor == null) {
            problems = problems or BAD_MEMBERS
            continue
        }
        offsets[id] = out.size()
        out.writeInt(owner.hashCode())
        out.writeInt(definitions.accessFlags[id].toInt())
        out.writeInt(definitions.codeOffsets[id])
        text(owner)
        text(member)
        text(descriptor)
    }
    val typeOffsets = IntArray(header.types) { -1 }
    for (id in typeOffsets.indices) {
        if (id % 256 == 0) checkpoint()
        val owner = type(id)?.substringBefore('[') ?: continue
        typeOffsets[id] = out.size()
        out.writeInt(owner.hashCode())
        text(owner)
    }
    val tableStart = out.size()
    for (at in offsets) out.writeInt(at)
    var literalBudget = 6_000_000
    var remainingHandlers = 1_000_000
    var instructions = 0
    var sites = 0
    var references = 0
    var dynamic = 0
    for ((id, offset) in definitions.codeOffsets.withIndex()) {
        if (id % 256 == 0) checkpoint()
        if (offset <= 0 || offsets[id] < 0) continue
        val body = table.codeItem(offset, checkpoint) { remainingHandlers -= it; remainingHandlers >= 0 }
        if (body == null || body.size !in 1..524_288) {
            problems = problems or BAD_CODE
            continue
        }
        var pc = 0
        var firstSite = true
        // Opcode zero starts a method group. A code item is bounded to 19 address bits.
        fun site(op: Int) {
            if (firstSite) out.writeInt(id)
            firstSite = false
            out.writeInt((op shl 24) or pc)
        }
        while (pc < body.size) {
            if (instructions++ % 1024 == 0) checkpoint()
            if (instructions > MAX_INSTRUCTIONS) throw ApkLimitExceeded()
            val first = body.word(pc)
            val width = dexItemWidth(pc, body.size, header.version, first, body::word)
            if (width == 0) {
                problems = problems or BAD_CODE
                break
            }
            val op = first and 255
            when (op) {
                0x1a, 0x1b -> {
                    val index = body.word(pc + 1).toLong() or (if (op == 0x1b) body.word(pc + 2).toLong() shl 16 else 0L)
                    val maxUnits = minOf(literalBudget, 1_048_576)
                    val value = if (maxUnits <= 0) null else table.literal(index, maxUnits)
                    literalBudget -= value?.length ?: maxUnits
                    if (value == null || first ushr 8 >= body.registers) problems = problems or BAD_STRINGS else {
                        site(op)
                        inlineText(value)
                        sites++
                    }
                }
                0x1c, 0x1f, 0x20, 0x22, 0x23, 0x24, 0x25, in 0x52..0x6d -> {
                    val offsetsForKind = if (op < 0x52) typeOffsets else fieldOffsets
                    val target = offsetsForKind.getOrNull(body.word(pc + 1)) ?: -1
                    if (target < 0) problems = problems or BAD_CODE else {
                        site(op)
                        out.writeInt(target)
                        references++
                    }
                }
                0x14, 0x15 -> {
                    val value = if (op == 0x15) body.word(pc + 1) shl 16 else body.word(pc + 1) or (body.word(pc + 2) shl 16)
                    if (value ushr 24 != 0) {
                        site(op)
                        out.writeInt(value)
                        references++
                    }
                }
                in 0x6e..0x72, in 0x74..0x78, 0xfa, 0xfb -> {
                    val target = body.word(pc + 1)
                    if (target !in offsets.indices || offsets[target] < 0) problems = problems or BAD_CODE else {
                        site(op)
                        out.writeShort(target)
                        sites++
                    }
                }
                0xfc, 0xfd -> dynamic++
            }
            pc += width
        }
        if (sites > MAX_SITES || references > MAX_SITES) throw ApkLimitExceeded()
        checkSize()
    }
    if (table.exhausted) problems = problems or BAD_STRINGS
    out.writeInt(classStart)
    out.writeInt(fieldStart)
    out.writeInt(methodStart)
    out.writeInt(tableStart)
    out.writeInt(header.methods)
    out.writeInt(problems)
    out.writeInt(dynamic)
    out.writeInt(instructions)
}

internal class DexAnalysisIndex(val dex: String, private val data: ByteBuffer, private val checkpoint: () -> Unit) {
    private val end = data.limit() - INDEX_FOOTER
    private val classes = data.getInt(end)
    private val fields = data.getInt(end + 4)
    private val methods = data.getInt(end + 8)
    private val offsets = data.getInt(end + 12)
    val count = data.getInt(end + 16)
    private val problems = data.getInt(end + 20)
    val dynamicCalls = data.getInt(end + 24)
    val instructions = data.getInt(end + 28)
    val bytes get() = data.limit()
    val classesComplete get() = problems and BAD_CLASSES == 0
    val membersComplete get() = problems and BAD_MEMBERS == 0
    val callsComplete get() = membersComplete && problems and BAD_CODE == 0
    val stringsComplete get() = membersComplete && problems and (BAD_CODE or BAD_STRINGS) == 0

    init {
        require(classes in 0..fields && fields <= methods && methods <= offsets && offsets <= end &&
            count in 0..65_536 && count <= (end - offsets) / 4)
    }

    private fun ByteBuffer.text(): String {
        val length = int
        val saved = position()
        if (length < 0) position(length.inv())
        val size = if (length < 0) int else length
        require(size in 0..minOf(3 * 1_048_576, remaining()))
        val result = String(ByteArray(size).also { get(it) }, Charsets.UTF_8)
        if (length < 0) position(saved)
        return result
    }

    fun relations(visit: (String, String, Boolean) -> Unit) {
        val input = data.duplicate().apply { position(classes) }
        var i = 0
        while (input.position() < fields) {
            if (i++ % 256 == 0) checkpoint()
            visit(input.text(), input.text(), input.get().toInt() == 1)
        }
    }

    fun fields(visit: (String, String, String) -> Unit) {
        val input = data.duplicate().apply { position(fields) }
        var i = 0
        while (input.position() < methods) {
            if (i++ % 256 == 0) checkpoint()
            val defined = input.get().toInt() == 1
            input.int
            val owner = input.text()
            val name = input.text()
            val descriptor = input.text()
            if (defined) visit(owner, name, descriptor)
        }
    }

    fun methods(ownerHashes: Set<Int>? = null, nativeOnly: Boolean = false, visit: (Int, MethodKey, Int) -> Unit) {
        for (id in 0 until count) {
            if (id % 256 == 0) checkpoint()
            val at = data.getInt(offsets + id * 4)
            if (at < 0 || ownerHashes != null && data.getInt(at) !in ownerHashes) continue
            val flags = data.getInt(at + 4)
            if (ownerHashes == null && flags == -1 || nativeOnly && flags and 0x100 == 0) continue
            visit(id, method(id), flags)
        }
    }

    fun method(id: Int): MethodKey {
        val at = data.getInt(offsets + id * 4)
        data.position(at + 12)
        return MethodKey(data.text(), data.text(), data.text())
    }

    fun codeOffset(id: Int) = data.getInt(data.getInt(offsets + id * 4) + 8)

    fun codeOffsets(visit: (Int) -> Unit) {
        for (id in 0 until count) {
            if (id % 256 == 0) checkpoint()
            val at = data.getInt(offsets + id * 4)
            if (at < 0 || data.getInt(at + 4) == -1) continue
            val code = data.getInt(at + 8)
            if (code > 0) visit(code)
        }
    }

    fun sites(strings: Boolean, visit: (caller: Int, address: Int, opcode: Int, target: Int, text: String?) -> Unit) {
        scan(strings) { caller, address, opcode, target, text ->
            if (strings || opcode >= 0x6e) visit(caller, address, opcode, target, text)
        }
    }

    fun resourceSites(ids: Set<Int>, visit: (Int, Int, Int) -> Unit) {
        scan(false) { caller, address, opcode, target, _ ->
            if ((opcode == 0x14 || opcode == 0x15) && target in ids) visit(caller, address, target)
        }
    }

    fun staticIntReads(visit: (String, String) -> Unit) {
        val seen = hashSetOf<Int>()
        val input = data.duplicate()
        scan(false) { _, _, opcode, target, _ ->
            if (opcode != 0x60 || !seen.add(target)) return@scan
            input.position(target + 4)
            val owner = input.text()
            val name = input.text()
            if (input.text() == "I") visit(owner, name)
        }
    }

    fun references(request: ApkQuery, visit: (Int, Int, Int, String, MethodKey?) -> Unit) {
        val owner = requireNotNull(request.className)
        val hash = owner.hashCode()
        val input = data.duplicate()
        scan(false) { caller, address, opcode, target, _ ->
            val kind = when {
                opcode < 0x1c -> return@scan
                opcode < 0x52 -> "type"
                opcode < 0x6e -> "field"
                else -> "method"
            }
            if (request.section != "class" && request.section != kind) return@scan
            val at = if (kind == "method") data.getInt(offsets + target * 4) else target
            if (data.getInt(at) != hash) return@scan
            input.position(at + if (kind == "method") 12 else 4)
            if (input.text() != owner) return@scan
            val key = if (kind == "type") null else MethodKey(owner, input.text(), input.text())
            if (request.memberName != null && request.memberName != key?.name ||
                request.descriptor != null && request.descriptor != key?.descriptor) return@scan
            visit(caller, address, opcode, kind, key)
        }
    }

    private inline fun scan(strings: Boolean, visit: (Int, Int, Int, Int, String?) -> Unit) {
        val input = data.duplicate().apply { position(offsets + count * 4) }
        var i = 0
        var caller = -1
        while (input.position() < end) {
            if (i++ % 1024 == 0) checkpoint()
            val site = input.int
            val opcode = site ushr 24
            if (opcode == 0) { caller = site; continue }
            val address = site and 0xffffff
            if (opcode == 0x1a || opcode == 0x1b) {
                if (strings) visit(caller, address, opcode, -1, input.text())
                else { val size = input.int; input.position(input.position() + size) }
            } else {
                val target = if (opcode >= 0x6e) input.short.toInt() and 0xffff else input.int
                if (!strings) visit(caller, address, opcode, target, null)
            }
        }
    }
}
