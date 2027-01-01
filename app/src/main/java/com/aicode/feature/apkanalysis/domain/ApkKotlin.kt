package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.value.ArrayEncodedValue
import com.android.tools.smali.dexlib2.iface.value.IntEncodedValue
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

private const val CONTINUATION = "Lkotlin/coroutines/Continuation;"
private const val OBJECT_TYPE = "Ljava/lang/Object;"
private const val SUSPEND_FLAG = 1 shl 13
private val metadataKinds = listOf("unknown", "class", "file_facade", "synthetic_class", "multifile_facade", "multifile_part")
private val continuationBases = setOf("ContinuationImpl", "RestrictedContinuationImpl", "SuspendLambda",
    "RestrictedSuspendLambda", "BaseContinuationImpl").mapTo(hashSetOf()) { "Lkotlin/coroutines/jvm/internal/$it;" }

internal fun ApkStudy.readUiDex(part: DexAnalysisIndex, read: (DexBackedDexFile) -> Unit) {
    checkpoint()
    if (!part.classesComplete || !part.membersComplete) {
        page.skip(part.dex, "partial_definitions")
        return
    }
    val entry = archive.dex.first { it.file.path == part.dex }
    try {
        val bytes = ZipFile(file).use { it.readAnalysisDex(entry, checkpoint) }
        read(DexBackedDexFile(null, bytes))
        page.decodedDex(part.dex)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (changed: ApkSourceChanged) {
        throw changed
    } catch (_: ApkLimitExceeded) {
        page.skip(part.dex, "dex_detail_limit")
    } catch (_: IOException) {
        page.skip(part.dex, "unreadable_dex_detail")
    } catch (_: RuntimeException) {
        page.skip(part.dex, "invalid_dex_detail")
    } catch (_: StackOverflowError) {
        page.skip(part.dex, "nested_dex_detail_limit")
    }
    checkpoint()
}

internal fun String.uiIdentifier(): Boolean = length in 1..512 && all {
    it.isLetterOrDigit() || it == '_' || it == '$' || it == '-'
}

internal fun String.uiClassName(): Boolean = length in 1..512 && split('.').all { it.uiIdentifier() }

internal fun MethodKey.uiSymbol(): Boolean = owner.uiClassName() && (name.uiIdentifier() || name == "<init>" || name == "<clinit>") &&
    descriptor.length <= MAX_METHOD_SIGNATURE_LENGTH && descriptor.all { it.isLetterOrDigit() || it in "()[];/_$-" }

internal fun String.uiParameters(): List<String> {
    val params = ArrayList<String>()
    var at = 1
    while (getOrNull(at) != ')') {
        val start = at
        while (getOrNull(at) == '[') at++
        val next = when (getOrNull(at)) {
            'L' -> indexOf(';', at) + 1
            'Z', 'B', 'S', 'C', 'I', 'F', 'D', 'J' -> at + 1
            else -> throw InvalidApk()
        }
        if (next <= at || params.size >= 512) throw InvalidApk()
        params.add(substring(start, next))
        at = next
    }
    return params
}

private class MetadataBudget(val checkpoint: () -> Unit) {
    var chars = 12_000_000
    var fields = 2_000_000
    var methods = 250_000
    fun charge(amount: Int) {
        chars -= amount
        if (chars < 0) throw ApkLimitExceeded()
    }
}

private class KotlinHeader {
    var kind = 1
    var version = emptyList<Int>()
    var extra = 0
    var data = emptyList<String>()
    var names = emptyList<String>()
}

private fun Annotation.kotlinHeader(budget: MetadataBudget): KotlinHeader {
    val header = KotlinHeader()
    if (elements.size > 32) throw ApkLimitExceeded()
    val seen = hashSetOf<String>()
    var remaining = 262_144
    for (field in elements) {
        budget.checkpoint()
        val name = field.name
        if (name.length > 32 || !seen.add(name)) throw ApkDecodeFailed()
        val value = field.value
        when (name) {
            "k", "xi" -> {
                val number = (value as? IntEncodedValue)?.value ?: throw ApkDecodeFailed()
                if (name == "k") header.kind = number else header.extra = number
            }
            "mv", "d1", "d2" -> {
                val items = (value as? ArrayEncodedValue)?.value ?: throw ApkDecodeFailed()
                val max = when (name) { "mv" -> 8; "d1" -> 64; else -> 8192 }
                if (items.size > max) throw ApkLimitExceeded()
                if (name == "mv") header.version = items.map { (it as? IntEncodedValue)?.value ?: throw ApkDecodeFailed() }
                else {
                    val strings = items.mapIndexed { index, item ->
                        if (index % 64 == 0) budget.checkpoint()
                        val text = (item as? StringEncodedValue)?.value ?: throw ApkDecodeFailed()
                        budget.charge(text.length + 1)
                        remaining -= text.length + 1
                        if (remaining < 0) throw ApkLimitExceeded()
                        text
                    }
                    if (name == "d1") header.data = strings else header.names = strings
                }
            }
        }
    }
    return header
}

private fun KotlinHeader.payload(checkpoint: () -> Unit): ByteArray {
    val text = data.joinToString("")
    if (text.isEmpty()) throw ApkDecodeFailed()
    val direct = text[0] == '\u0000'
    val start = if (direct || text[0] == '\uffff') 1 else 0
    val output = ByteArray(if (direct) text.length - start else (text.length - start) * 7 / 8)
    var bits = 0
    var count = 0
    var cursor = 0
    for (i in start until text.length) {
        if (i % 4096 == 0) checkpoint()
        val ch = text[i].code
        if (direct) {
            if (ch > 255) throw ApkDecodeFailed()
            output[cursor++] = ch.toByte()
        } else {
            if (ch > 127) throw ApkDecodeFailed()
            bits = bits or (((ch - 1) and 127) shl count)
            count += 7
            if (count >= 8) {
                output[cursor++] = bits.toByte()
                bits = bits ushr 8
                count -= 8
            }
        }
    }
    return output
}

private class KmMessage(bytes: ByteArray, budget: MetadataBudget) {
    private val ints = hashMapOf<Int, Int>()
    private val bodies = hashMapOf<Int, MutableList<ByteArray>>()
    init {
        ApkProto(bytes, budget.checkpoint).fields { number, wire, value, data ->
            if (--budget.fields < 0) throw ApkLimitExceeded()
            if (wire == 0) ints[number] = value.toInt()
            if (data != null) {
                val list = bodies.getOrPut(number) { mutableListOf() }
                if (list.size >= 8192) throw ApkLimitExceeded()
                list.add(data)
            }
        }
    }
    fun int(id: Int) = ints[id]
    fun list(id: Int): List<ByteArray> = bodies[id].orEmpty()
    fun one(id: Int): ByteArray? {
        val list = list(id)
        if (list.size > 1) throw ApkDecodeFailed()
        return list.firstOrNull()
    }
    fun has(id: Int) = id in ints || id in bodies
}

private val predefined = listOf("Any", "Nothing", "Unit", "Throwable", "Number", "Byte", "Double", "Float", "Int", "Long",
    "Short", "Boolean", "Char", "CharSequence", "String", "Comparable", "Enum", "Array", "ByteArray", "DoubleArray",
    "FloatArray", "IntArray", "LongArray", "ShortArray", "BooleanArray", "CharArray", "Cloneable", "Annotation") +
    listOf("Iterable", "MutableIterable", "Collection", "MutableCollection", "List", "MutableList", "Set", "MutableSet",
        "Map", "MutableMap", "Map.Entry", "MutableMap.MutableEntry", "Iterator", "MutableIterator", "ListIterator",
        "MutableListIterator").map { "collections/$it" }

private class KmNames(table: ByteArray, private val strings: List<String>, private val budget: MetadataBudget) {
    private val records = ArrayList<KmMessage>()
    init {
        for (bytes in KmMessage(table, budget).list(1)) {
            val record = KmMessage(bytes, budget)
            val count = record.int(1) ?: 1
            if (count !in 1..8192 - records.size) throw ApkLimitExceeded()
            repeat(count) { records.add(record) }
        }
    }
    fun resolve(index: Int?): String {
        if (index == null) throw ApkDecodeFailed()
        val record = records.getOrNull(index) ?: throw ApkDecodeFailed()
        if (record.has(4) || record.has(5)) throw ApkDecodeFailed()
        val base = record.one(6)?.let {
            if (it.size > MAX_METHOD_SIGNATURE_LENGTH) throw ApkLimitExceeded()
            it.toString(Charsets.UTF_8)
        } ?: record.int(2)?.let { "kotlin/" + (predefined.getOrNull(it) ?: throw ApkDecodeFailed()) }
            ?: strings.getOrNull(index) ?: throw ApkDecodeFailed()
        if (base.length > MAX_METHOD_SIGNATURE_LENGTH) throw ApkLimitExceeded()
        budget.charge(base.length)
        return when (record.int(3) ?: 0) {
            0 -> base
            1 -> base.replace('$', '.')
            2 -> if (base.startsWith('L') && base.endsWith(';')) base.substring(1, base.length - 1).replace('$', '.')
                else throw ApkDecodeFailed()
            else -> throw ApkDecodeFailed()
        }
    }
}

private val primitiveNames = mapOf("I" to "Int", "J" to "Long", "B" to "Byte", "C" to "Char", "S" to "Short",
    "D" to "Double", "F" to "Float", "Z" to "Boolean")
private val primitiveCodes = primitiveNames.entries.associate { it.value to it.key }
private val javaTypes = setOf("String", "CharSequence", "Throwable", "Number", "Enum", "Comparable", "Cloneable")

private data class KmType(val name: String?, val nullable: Boolean) {
    val label get() = (name?.substringAfterLast('/') ?: "*") + if (nullable) "?" else ""
    fun descriptor(result: Boolean = false): String? {
        val type = name ?: return null
        if (type == "kotlin/Any") return OBJECT_TYPE
        if (type == "kotlin/Unit" && result && !nullable) return "V"
        if (type == "kotlin/Array") return null
        if (type.startsWith("kotlin/collections/")) {
            val collection = type.substringAfterLast('/').removePrefix("Mutable").replace(".MutableEntry", "\$Entry").replace('.', '$')
            return if (collection == "Iterable") "Ljava/lang/Iterable;" else "Ljava/util/$collection;"
        }
        if (type.startsWith("kotlin/")) {
            val simple = type.removePrefix("kotlin/")
            if (simple in javaTypes) return "Ljava/lang/$simple;"
            if (simple.endsWith("Array")) primitiveCodes[simple.removeSuffix("Array")]?.let { return "[$it" }
            primitiveCodes[simple]?.let {
                if (!nullable) return it
                val boxed = when (simple) { "Int" -> "Integer"; "Char" -> "Character"; else -> simple }
                return "Ljava/lang/$boxed;"
            }
            if (simple.startsWith("Function") && simple.drop(8).toIntOrNull() != null) return "Lkotlin/jvm/functions/$simple;"
        }
        return "L${type.replace('.', '$')};"
    }
}

private data class KmFunction(
    val source: String, val jvm: String, val explicit: String?, val params: List<KmType>, val receiver: KmType?,
    val result: KmType, val suspending: Boolean,
) {
    fun descriptor(): String? {
        if (explicit != null) return explicit
        val arguments = (listOfNotNull(receiver) + params).map { it.descriptor() ?: return null }
        return arguments.joinToString("", "(", if (suspending) "$CONTINUATION)$OBJECT_TYPE" else ")${result.descriptor(true) ?: return null}")
    }
    fun signature() = buildString {
        if (suspending) append("suspend ")
        append("fun ")
        if (receiver != null) append(receiver.label).append('.')
        append(source).append(params.joinToString(", ", "(", ")") { it.label })
        append(": ").append(result.label)
    }
}

private class KmDecoder(private val budget: MetadataBudget, private val header: KotlinHeader) {
    private val data = header.payload(budget.checkpoint)
    private val size = readMethodUleb(ByteBuffer.wrap(data), 0, data.size) ?: throw ApkDecodeFailed()
    private val start = if (size.first <= data.size - size.second) size.second + size.first.toInt() else throw ApkDecodeFailed()
    private val names = KmNames(data.copyOfRange(size.second, start), header.names, budget)
    private val root = KmMessage(data.copyOfRange(start, data.size), budget)
    private val types = root.one(30)?.let { KmMessage(it, budget) }
    val count get() = if (header.kind == 3) 1 else root.list(if (header.kind == 1) 9 else 3).size
    var partial = false

    fun functions(owner: String, originalOwner: String): List<KmFunction> {
        if (header.kind == 1) {
            val declared = names.resolve(root.int(3)).replace('/', '.')
            if (declared != owner.replace('$', '.') && declared != originalOwner.replace('$', '.')) throw ApkDecodeFailed()
        }
        if (header.kind == 3) return listOf(function(root))
        return root.list(if (header.kind == 1) 9 else 3).mapNotNull { bytes ->
            try { function(KmMessage(bytes, budget)) } catch (_: ApkDecodeFailed) { partial = true; null }
        }
    }

    private fun function(fn: KmMessage): KmFunction {
        if (fn.has(10) || fn.has(11) || fn.has(13)) throw ApkDecodeFailed()
        val table = fn.one(30)?.let { KmMessage(it, budget) } ?: types
        fun type(msg: KmMessage, field: Int, indexField: Int): KmType {
            val id = msg.int(indexField)
            val bytes = (if (id != null) table?.list(1)?.getOrNull(id) else msg.one(field)) ?: throw ApkDecodeFailed()
            budget.charge(bytes.size)
            val value = KmMessage(bytes, budget)
            val nullable = value.int(3) == 1 || id != null && id >= (table?.int(2) ?: Int.MAX_VALUE)
            val name = value.int(6)?.let { names.resolve(it) }
            if (name != null && !name.replace('/', '.').uiClassName()) throw ApkDecodeFailed()
            if (name == null && !value.has(7) && !value.has(9) && !value.has(12)) throw ApkDecodeFailed()
            return KmType(name, nullable)
        }
        val source = names.resolve(fn.int(2))
        val signature = fn.one(100)?.let { KmMessage(it, budget) }
        val jvm = signature?.int(1)?.let { names.resolve(it) } ?: source
        val explicit = signature?.int(2)?.let { names.resolve(it) }
        if (!source.uiIdentifier() || !jvm.uiIdentifier() || fn.list(6).size > 512) throw ApkDecodeFailed()
        val old = fn.int(1) ?: 6
        val flags = fn.int(9) ?: ((old and 63) or ((old ushr 8) shl 6))
        val params = fn.list(6).map { type(KmMessage(it, budget), 3, 5) }
        val receiver = if (fn.has(5) || fn.has(8)) type(fn, 5, 8) else null
        val result = type(fn, 3, 7)
        val cost = source.length + result.label.length + (receiver?.label?.length ?: 0) + params.sumOf { it.label.length + 2 }
        if (cost > 7168) throw ApkLimitExceeded()
        budget.charge(cost)
        return KmFunction(source, jvm, explicit, params, receiver, result, flags and SUSPEND_FLAG != 0)
    }
}

private fun String.kotlinType(): String = when {
    this == "V" -> "Unit"
    this == OBJECT_TYPE -> "Any"
    this in primitiveNames -> primitiveNames.getValue(this)
    startsWith('[') -> if (drop(1) in primitiveNames) primitiveNames.getValue(drop(1)) + "Array" else "Array<*>"
    else -> removeSuffix(";").substringAfterLast('/', removePrefix("L").removeSuffix(";"))
}

private fun MethodKey.suspendAbi(aliases: R8Aliases): Boolean {
    if (!descriptor.endsWith(";)$OBJECT_TYPE")) return false
    val last = descriptor.uiParameters().lastOrNull() ?: return false
    return aliases.descriptor(last) == CONTINUATION
}

private fun MethodKey.approximate(suspending: Boolean): String {
    val args = descriptor.uiParameters().dropLast(if (suspending) 1 else 0)
    val result = if (suspending) "?" else descriptor.substringAfter(')').kotlinType()
    return (if (suspending) "suspend " else "") + "fun $name" + args.joinToString(", ", "(", "): $result") { it.kotlinType() }
}

private fun ApkStudy.kotlinDeclarations(
    part: DexAnalysisIndex, owner: String, methods: List<Int>, continuations: BooleanArray, functions: List<KmFunction>,
): Map<Int, KmFunction> {
    if (functions.isEmpty() || methods.isEmpty()) return emptyMap()
    val exact = hashMapOf<MethodKey, KmFunction?>()
    val descriptors = hashSetOf<String>()
    for ((i, fn) in functions.withIndex()) {
        if (i % 64 == 0) checkpoint()
        val descriptor = fn.descriptor()?.takeIf { it.length <= MAX_METHOD_SIGNATURE_LENGTH } ?: continue
        descriptors.add(descriptor)
        val key = MethodKey(owner, fn.jvm, descriptor)
        if (key in exact) {
            page.ambiguous = true
            exact[key] = null
        } else exact[key] = fn
    }
    fun declaration(key: MethodKey): MethodKey? {
        val raw = if (key.owner == owner) key else key.copy(owner = owner)
        if (mapping == null || raw in exact) return raw
        val typed = aliases.types(key)
        if (typed.descriptor !in descriptors && raw.descriptor !in descriptors) return null
        if (typed in exact) return typed
        val mapped = aliases.method(key)
        return if (mapped in exact) mapped else raw.copy(name = mapped.name)
    }
    val claimed = hashMapOf<MethodKey, Int>()
    val matches = hashMapOf<Int, KmFunction>()
    for ((i, id) in methods.withIndex()) {
        if (i % 128 == 0) checkpoint()
        val key = declaration(part.method(id)) ?: continue
        val fn = exact[key] ?: continue
        if (fn.suspending && !continuations[id]) continue
        val previous = claimed.put(key, id)
        if (previous == null) matches[id] = fn else {
            page.ambiguous = true
            matches.remove(previous)
        }
    }
    return matches
}

internal fun ApkStudy.kotlinView() {
    val budget = MetadataBudget(checkpoint)
    val owners = request.className?.let { owner ->
        aliases.compiledNames(owner).filterTo(hashSetOf()) { it == owner || aliases.owner(it) == owner }
    }
    val filter = owners?.mapTo(hashSetOf()) { it.hashCode() }
    val wantFunctions = request.section != "metadata"
    val query = request.query
    var recognized = false
    for (part in parts) {
        checkpoint()
        val ids = hashMapOf<String, MutableList<Int>>()
        val continuations = BooleanArray(part.count)
        if (wantFunctions || !recognized) part.methods(filter) { id, key, flags ->
            if (!wantFunctions && recognized || flags == -1 || owners != null && key.owner !in owners ||
                key.name.startsWith('<') || flags and 0x1040 != 0) return@methods
            if (!key.uiSymbol()) {
                if (wantFunctions) page.skip(part.dex, "unsupported_method_symbol")
                return@methods
            }
            if (key.suspendAbi(aliases)) {
                recognized = true
                continuations[id] = true
            }
            if (wantFunctions) ids.getOrPut(key.owner) { mutableListOf() }.add(id)
        }
        fun emit(id: Int, key: MethodKey, fn: KmFunction?, evidence: String, stateMachine: Boolean = false) {
            val abi = continuations[id]
            continuations[id] = false
            val suspending = fn?.suspending ?: abi
            val original by lazy(LazyThreadSafetyMode.NONE) { aliases.method(key) }
            val signature by lazy(LazyThreadSafetyMode.NONE) { fn?.signature() ?: original.approximate(suspending) }
            if (!key.owner.contains(query, true) && !key.name.contains(query, true) && !evidence.contains(query, true) &&
                !aliases.owner(key.owner).contains(query, true) && !signature.contains(query, true) &&
                !original.name.contains(query, true)) return
            page.add {
                put("kind", if (stateMachine) "state_machine" else "function")
                put("dex", part.dex)
                put("methodIndex", id)
                methodFields(key)
                mappedMethod(key, aliases)
                put("evidence", evidence)
                put("signature", signature)
                put("approximate", true)
                put("continuationAbi", abi)
                put("suspendCandidate", suspending)
                if (fn != null) {
                    put("sourceName", fn.source)
                    put("metadataSuspend", fn.suspending)
                    put("extensionReceiver", fn.receiver != null)
                }
            }
        }
        readUiDex(part) { dex ->
            for ((position, cls) in dex.classes.withIndex()) {
                if (position % 64 == 0) checkpoint()
                if (budget.fields < 0 || budget.chars < 0 || budget.methods < 0) throw ApkLimitExceeded()
                val name = methodDescriptorToName(cls.type) ?: continue
                if (owners != null && name !in owners || !name.uiClassName()) continue
                if (cls.annotations.size > 128) throw ApkLimitExceeded()
                var metadata: Annotation? = null
                var debug = false
                for (annotation in cls.annotations) {
                    when (aliases.descriptor(annotation.type)) {
                        "Lkotlin/Metadata;" -> if (metadata != null) throw InvalidApk() else metadata = annotation
                        "Lkotlin/coroutines/jvm/internal/DebugMetadata;" -> debug = true
                    }
                }
                val machine = debug || cls.superclass?.let { aliases.descriptor(it) in continuationBases } == true
                if (metadata == null && !machine) continue
                recognized = true
                val originalName = aliases.owner(name)
                var header: KotlinHeader? = null
                var declared = 0
                var functions = emptyList<KmFunction>()
                val status = try {
                    header = metadata?.kotlinHeader(budget)
                    when {
                        header == null -> "debug_or_base_only"
                        header.kind !in 1..5 || (header.version.firstOrNull() ?: 0) !in 1..2 -> "unsupported_metadata_version_or_kind"
                        header.kind == 4 -> "multifile_facade_parts_only"
                        header.kind == 3 && header.data.isEmpty() -> "synthetic_header_only"
                        header.data.isEmpty() -> "missing_metadata_payload"
                        else -> {
                            val decoder = KmDecoder(budget, header)
                            declared = decoder.count
                            functions = decoder.functions(name, originalName)
                            if (decoder.partial) "unsupported_function_metadata" else "function_table"
                        }
                    }
                } catch (_: ApkLimitExceeded) { "metadata_limit" } catch (_: ApkDecodeFailed) { "invalid_metadata" }
                if (status.startsWith("unsupported") || status == "missing_metadata_payload" || status == "invalid_metadata" ||
                    status.endsWith("limit")) page.skip(part.dex, status)
                val data = header
                val kind = data?.kind?.let { metadataKinds.getOrNull(it) } ?: "unknown"
                if (request.section != "functions" && (name.contains(query, true) || originalName.contains(query, true) ||
                    kind.contains(query, true) || functions.any { it.source.contains(query, true) || it.jvm.contains(query, true) })) page.add {
                    put("kind", "metadata")
                    put("dex", part.dex)
                    put("className", name)
                    if (originalName != name) put("originalClass", originalName)
                    put("evidence", if (metadata != null) "kotlin.Metadata" else if (debug) "DebugMetadata" else "continuation_base")
                    put("decodeStatus", status)
                    put("debugMetadata", debug)
                    if (data != null) {
                        put("k", data.kind)
                        put("metadataKind", kind)
                        put("mv", JsonArray(data.version.map(::JsonPrimitive)))
                        put("xi", data.extra)
                        put("d1Count", data.data.size)
                        put("d2Count", data.names.size)
                        put("declaredFunctions", declared)
                        put("decodedFunctions", functions.size)
                    }
                }
                if (!wantFunctions) continue
                val methods = ids[name].orEmpty()
                budget.methods -= methods.size
                if (budget.methods < 0) throw ApkLimitExceeded()
                val matches = kotlinDeclarations(part, originalName, methods, continuations, functions)
                for ((i, id) in methods.withIndex()) {
                    if (i % 128 == 0) checkpoint()
                    val key = part.method(id)
                    val fn = matches[id]
                    when {
                        fn != null -> emit(id, key, fn, if (fn.explicit != null) "metadata_jvm_signature" else "metadata_erased_types")
                        machine && key.descriptor == "($OBJECT_TYPE)$OBJECT_TYPE" && aliases.method(key).name == "invokeSuspend" ->
                            emit(id, key, null, if (debug) "debug_metadata_invoke_suspend" else "continuation_base_invoke_suspend", true)
                        continuations[id] -> emit(id, key, null, "continuation_object_abi")
                        metadata != null && status != "function_table" -> emit(id, key, null, "metadata_class_dex_signature_only")
                    }
                }
                if (matches.size < functions.size) page.skip(part.dex, "unmatched_metadata_functions")
            }
        }
        if (wantFunctions) for (id in continuations.indices) {
            if (id % 256 == 0) checkpoint()
            if (continuations[id]) emit(id, part.method(id), null, "continuation_object_abi")
        }
        if (budget.fields < 0 || budget.chars < 0 || budget.methods < 0) { page.budgetReached = true; return }
    }
    if (!recognized) page.unrecognized("kotlin_abi_unavailable")
}
