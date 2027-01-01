package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val TRACE_METHODS = 512
private const val TRACE_MAX_SIGNATURE = 1536
private const val TRACE_MAX_SOURCES = 8
private const val TRACE_MAX_MOVES = 24
private const val TRACE_MAX_EDGES = 4096

internal data class ValueLocation(val dex: String, val index: Int, val key: MethodKey)

internal fun JsonObjectBuilder.valueLocation(location: ValueLocation) {
    put("dex", location.dex)
    put("methodIndex", location.index)
    methodFields(location.key)
}

internal data class ValueSource(
    val address: Int?, val register: Int, val width: Int, val kind: String, val opcode: Opcode?,
    val parameter: Int?, val producer: Int?, val type: String?,
)

internal class ValueOperand(
    val address: Int, val register: Int, val width: Int, val sources: List<ValueSource>,
    val ambiguous: Boolean, val unknown: Boolean,
)

internal fun JsonObjectBuilder.valueEvidence(value: ValueOperand, includeTypes: Boolean = false) {
    put("register", value.register)
    put("width", value.width)
    put("unknown", value.unknown)
    put("ambiguous", value.ambiguous)
    put("sources", JsonArray(value.sources.map { source -> buildJsonObject {
        put("kind", source.kind)
        put("register", source.register)
        if (source.parameter != null) put("parameterIndex", source.parameter)
        if (includeTypes && source.type != null) put("sourceType", source.type)
        if (source.address != null) put("address", source.address)
        if (source.opcode != null) put("opcode", source.opcode.toString())
        if (source.producer != null) put("producerAddress", source.producer)
    } }))
}

internal class ValueCall(
    val address: Int, val opcode: Opcode, val target: MethodKey, val receiver: ValueOperand?,
    val arguments: List<ValueOperand>, val result: ValueSource?,
)

internal class ValueField(
    val key: MethodKey, val address: Int, val opcode: Opcode, val instance: Int?,
    val read: ValueSource?, val write: ValueOperand?,
)

internal class ValueBody(
    val location: ValueLocation, val parameters: List<ValueSource>, val calls: List<ValueCall>,
    val returns: List<ValueOperand>, val fields: List<ValueField>,
)

internal class ValueDecoder(private val study: ApkStudy) {
    private val page = study.page
    private val checkpoint = study.checkpoint
    private var bytes = 3 * DEX_BATCH_BYTES
    private var units = 384_000
    private var characters = 2_000_000
    private var records = 64_000
    private var work = 500_000
    private var classes = 240_000
    private var members = 400_000
    private var handlers = 80_000
    private val metadata = DexMethodBudget(charsRemaining = 2_000_000)
    private var heapBytes = Runtime.getRuntime().run {
        ((maxMemory() - totalMemory() + freeMemory()) / 12).coerceIn(0L, MAX_DEX_BYTES)
    }
    private val mapped = mutableMapOf<String, DexTraceReader>()
    private val seen = hashSetOf<Pair<String, Int>>()

    private fun open(zip: ZipFile, name: String, part: DexAnalysisIndex): DexTraceReader {
        mapped[name]?.let { return it }
        val entry = study.archive.dex.singleOrNull { it.file.path == name } ?: throw InvalidApk()
        if (entry.file.bytes !in 1L..minOf(bytes, DEX_BATCH_BYTES)) throw FlowStop("trace_dex_limit")
        bytes -= entry.file.bytes
        val data = zip.entryBuffer(entry.file, requireNotNull(study.file.parentFile), checkpoint, heapBytes)
        if (data.hasArray()) heapBytes -= entry.file.bytes
        val table = DexMethodTable.open(data, metadata, checkpoint) ?: throw InvalidApk()
        if (table.header != entry.header || table.header.methods != part.count) throw InvalidApk()
        val reader = DexTraceReader(table, checkpoint)
        mapped[name] = reader
        return reader
    }

    fun decode(
        wanted: Collection<ValueLocation>, deferred: ((ValueLocation) -> Unit)? = null, accept: (ValueBody) -> Unit,
    ) {
        val selected = ArrayList<ValueLocation>()
        for (location in wanted) {
            checkpoint()
            val id = location.dex to location.index
            if (id in seen) continue
            if (seen.size >= TRACE_METHODS) {
                page.skip(location.dex, "trace_method_limit")
                deferred?.invoke(location)
                break
            }
            seen.add(id)
            selected.add(location)
        }
        if (selected.isEmpty()) return
        val batches = selected.groupBy { it.dex }
        val parts = study.parts.associateBy { it.dex }
        val positions = mutableMapOf<String, Map<Int, DexMethodTable.MethodPosition>>()
        ZipFile(study.file).use { zip ->
            // Prepare each shard once, but spend the shared budget in continuation order.
            for (location in selected) {
                checkpoint()
                val name = location.dex
                val part = parts[name] ?: throw InvalidApk()
                if (records < 0 || work < 0 || characters < 0) {
                    page.skip(name, "trace_work_limit")
                    deferred?.invoke(location)
                    break
                }
                val methods = positions.getOrPut(name) {
                    guard(name, location, deferred) {
                        val reader = open(zip, name, part)
                        classes -= reader.table.header.classes
                        if (classes < 0) throw FlowStop("trace_class_limit")
                        reader.table.methodPositions(batches.getValue(name).mapTo(hashSetOf()) { it.index }) { count ->
                            members -= count
                            if (members < 0) throw FlowStop("trace_member_limit")
                        }.also { if (it.isEmpty()) page.skip(name, "missing_definition") }
                    }.orEmpty()
                }
                if (methods.isEmpty()) continue
                val body = guard(name, location, deferred) {
                    val position = methods[location.index] ?: throw FlowStop("missing_definition")
                    if (location.key.descriptor.length > TRACE_MAX_SIGNATURE) throw FlowStop("trace_signature_limit")
                    val code = mapped.getValue(name).read(location, position, part.codeOffset(location.index), ::chargeHandlers) { size ->
                        if (size > units) throw FlowStop("trace_code_limit")
                        units -= size
                    }
                    val graph = buildFlow(code, checkpoint) { throw FlowStop("unknown_opcode", it) }
                    val flow = RegisterFlow(graph, checkpoint)
                    flow.resolve()
                    for (issue in flow.issues) page.skip(name, issue)
                    if ("unknown_parameters" in flow.issues) throw FlowStop("unknown_parameters")
                    summarize(location, graph, flow)
                } ?: continue
                page.decodedMethod(name, location.index)
                accept(body)
            }
        }
    }

    private fun chargeHandlers(count: Int): Boolean {
        if (count > handlers) throw FlowStop("trace_handler_limit")
        handlers -= count
        return true
    }

    private inline fun <T> guard(
        dex: String, location: ValueLocation, noinline deferred: ((ValueLocation) -> Unit)?, read: () -> T,
    ): T? {
        try {
            return read()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (stop: FlowStop) {
            when (stop.reason) {
                "trace_record_limit", "trace_work_limit", "trace_code_limit", "trace_handler_limit", "trace_dex_limit",
                "trace_class_limit", "trace_member_limit", "trace_string_limit" -> deferred?.invoke(location)
            }
            page.skip(dex, stop.reason)
        } catch (_: ApkLimitExceeded) {
            page.skip(dex, "trace_decode_limit")
        } catch (_: InvalidApk) {
            page.skip(dex, "invalid_trace_code")
        } catch (_: IOException) {
            page.skip(dex, "trace_read_error")
        } catch (_: RuntimeException) {
            page.skip(dex, "invalid_trace_code")
        } catch (_: StackOverflowError) {
            page.skip(dex, "invalid_trace_code")
        }
        return null
    }

    private fun record(chars: Int = 0) {
        characters -= chars
        if (--records < 0 || characters < 0) throw FlowStop("trace_record_limit")
        if (records % 128 == 0) checkpoint()
    }

    private fun owner(type: String): String {
        if (type.length > 514 || !type.startsWith('L')) throw InvalidApk()
        return methodDescriptorToName(type) ?: throw InvalidApk()
    }

    private fun key(type: String, name: String, descriptor: String): MethodKey {
        if (name.length !in 1..512 || descriptor.length !in 1..TRACE_MAX_SIGNATURE) throw FlowStop("trace_signature_limit")
        if (name.any(Char::isISOControl) || descriptor.any(Char::isISOControl)) throw InvalidApk()
        record(type.length + name.length + descriptor.length)
        return MethodKey(owner(type), name, descriptor)
    }

    private fun summarize(location: ValueLocation, graph: MethodFlow, flow: RegisterFlow): ValueBody {
        val parameters = graph.code.method.parameterTypes
        val reads = flow.uses.groupBy { it.address }
        val definitions = flow.definitions.filter { it.address != null }.associateBy { it.address }
        val results = flow.definitions.filter { it.producer != null }.associateBy { it.producer }
        val cache = hashMapOf<RegisterSite, ValueSource>()
        fun op(pc: Int) = graph.instructions.getValue(pc).opcode
        fun reference(pc: Int) = (graph.instructions.getValue(pc) as ReferenceInstruction).reference
        fun source(site: RegisterSite): ValueSource = cache.getOrPut(site) {
            val pc = site.address
            val opcode = pc?.let(::op)
            val type = when {
                site.parameter != null -> parameters[site.parameter].toString()
                site.kind == "receiver" -> location.key.owner.dexDescriptor()
                opcode == Opcode.NEW_INSTANCE -> (reference(requireNotNull(pc)) as TypeReference).type
                site.producer != null -> (reference(site.producer) as? MethodReference)?.returnType
                opcode == Opcode.IGET_OBJECT || opcode == Opcode.SGET_OBJECT -> (reference(requireNotNull(pc)) as FieldReference).type
                else -> null
            }?.takeIf { it.startsWith('L') }?.let(::owner)
            record(type?.length ?: 0)
            ValueSource(pc, site.register, site.width, site.kind, opcode, site.parameter, site.producer, type)
        }
        fun operand(use: RegisterSite): ValueOperand {
            val sources = linkedSetOf<ValueSource>()
            val seen = hashSetOf<RegisterSite>()
            var ambiguous = false
            var unknown = false
            fun follow(current: RegisterSite, depth: Int) {
                if (--work < 0) throw FlowStop("trace_work_limit")
                if (work % 256 == 0) checkpoint()
                if (!seen.add(current)) return
                if (current.ambiguous) ambiguous = true
                if (current.unknown || current.links.isEmpty()) unknown = true
                if (depth > TRACE_MAX_MOVES || seen.size > 64) throw FlowStop("trace_move_limit")
                for (definition in current.links) {
                    val pc = definition.address
                    val opcode = pc?.let(::op)
                    if (opcode != null && opcode in copyOps) {
                        val read = reads[pc]?.singleOrNull() ?: throw InvalidApk()
                        follow(read, depth + 1)
                    } else if (definition.unknown) unknown = true
                    else if (sources.add(source(definition)) && sources.size > TRACE_MAX_SOURCES) throw FlowStop("trace_source_limit")
                }
            }
            follow(use, 0)
            record()
            return ValueOperand(requireNotNull(use.address), use.register, use.width, sources.toList(),
                ambiguous || unknown || sources.size != 1, unknown || sources.isEmpty())
        }
        val formals = flow.definitions.filter { it.address == null }.map(::source)
        val calls = mutableListOf<ValueCall>()
        val returns = mutableListOf<ValueOperand>()
        val fields = mutableListOf<ValueField>()
        val returnOp = when (location.key.descriptor.substringAfter(')').first()) {
            'V' -> Opcode.RETURN_VOID
            'J', 'D' -> Opcode.RETURN_WIDE
            'L', '[' -> Opcode.RETURN_OBJECT
            else -> Opcode.RETURN
        }
        for ((n, entry) in graph.instructions.entries.withIndex()) {
            if (n % 128 == 0) checkpoint()
            val (pc, instruction) = entry
            val opcode = instruction.opcode
            val uses = reads[pc].orEmpty()
            if (uses.isEmpty() && pc !in definitions && pc !in results) continue
            if (uses.firstOrNull()?.kind == "return") {
                if (opcode != returnOp) throw InvalidApk()
                returns.add(operand(uses.single()))
                continue
            }
            if (instruction !is ReferenceInstruction) continue
            val value = graph.code.dexFile.opcodes.getOpcodeValue(opcode)?.toInt() ?: throw InvalidApk()
            when (value) {
                in 0x6e..0x72, in 0x74..0x78 -> {
                    if (uses.any { it.kind == "argument_word" }) continue
                    val target = instruction.reference as MethodReference
                    val receiver = uses.firstOrNull()?.takeIf { it.kind == "instance" }?.let(::operand)
                    if ((receiver == null) != (opcode == Opcode.INVOKE_STATIC || opcode == Opcode.INVOKE_STATIC_RANGE)) throw InvalidApk()
                    val arguments = uses.filter { it.kind == "argument" }.map(::operand)
                    if (arguments.size != target.parameterTypes.size) throw InvalidApk()
                    calls.add(ValueCall(pc, opcode, key(target.definingClass, target.name, target.descriptor()),
                        receiver, arguments, results[pc]?.let(::source)))
                }
                in 0x52..0x6d -> {
                    val ref = instruction.reference as FieldReference
                    val type = ref.type
                    val variant = when (type.first()) {
                        'I', 'F' -> 0
                        'J', 'D' -> 1
                        'L', '[' -> 2
                        'Z' -> 3
                        'B' -> 4
                        'C' -> 5
                        'S' -> 6
                        else -> throw InvalidApk()
                    }
                    if ((value - 0x52) % 7 != variant || methodDescriptorToName(type) == null) throw InvalidApk()
                    val field = key(ref.definingClass, ref.name, type)
                    val instance = (instruction as? TwoRegisterInstruction)?.registerB
                    val read = definitions[pc]?.let(::source)
                    val write = if (read == null) operand(uses.first { it.operand == 0 }) else null
                    fields.add(ValueField(field, pc, opcode, instance, read, write))
                }
                0xfa, 0xfb -> page.skip(location.dex, "unresolved_invoke_polymorphic")
            }
        }
        return ValueBody(location, formals, calls, returns, fields)
    }
}

private val copyOps = setOf(Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16, Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16,
    Opcode.MOVE_WIDE_16, Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16, Opcode.CHECK_CAST)

private data class ValueInvocation(val body: ValueBody, val call: ValueCall)
private data class FieldAccess(val body: ValueBody, val field: ValueField)
private data class ValueFocus(
    val root: MethodKey, val method: MethodKey, val source: ValueSource? = null, val forward: Boolean = true,
    val context: List<ValueInvocation> = emptyList(),
)
private data class ValueLink(val root: MethodKey, val site: Any, val slot: Int, val other: FieldAccess? = null)

internal fun ApkStudy.valueTrace() {
    val tracer = MethodValues(this)
    try {
        tracer.run()
    } catch (stop: FlowStop) {
        page.skip("dex", stop.reason)
    }
}

private class MethodValues(private val study: ApkStudy) {
    private val request = study.request
    private val page = study.page
    private val checkpoint = study.checkpoint
    private val decoder = ValueDecoder(study)
    private val loaded = hashSetOf<MethodKey>()
    private val bodies = hashMapOf<MethodKey, ValueBody>()
    private val callers = hashMapOf<MethodKey, MutableList<ValueInvocation>>()
    private val accesses = hashMapOf<MethodKey, MutableList<FieldAccess>>()
    private val scanned = hashSetOf<MethodKey>()
    private val scannedFields = hashSetOf<MethodKey>()
    private val visited = hashSetOf<ValueFocus>()
    private val links = hashSetOf<ValueLink>()
    private val next = linkedSetOf<ValueFocus>()
    private var depth = 0
    private var work = 120_000
    private var indexBytes = 512L * 1024 * 1024
    private var fieldOwners = 12

    private fun charge() {
        if (--work < 0) throw FlowStop("trace_work_limit")
        if (work % 128 == 0) checkpoint()
    }

    private fun enqueue(focus: ValueFocus) {
        if (depth >= request.depth || !visited.add(focus)) return
        if (visited.size > TRACE_MAX_EDGES) throw FlowStop("trace_node_limit")
        next.add(focus)
    }

    private fun MutableSet<MethodKey>.include(key: MethodKey) {
        if (key.descriptor.length > TRACE_MAX_SIGNATURE) {
            page.skip("dex", "trace_signature_limit")
        } else if (size < TRACE_METHODS || key in this) add(key)
        else page.skip("dex", "trace_method_limit")
    }

    fun run() {
        val roots = linkedSetOf<MethodKey>()
        val owner = requireNotNull(request.className)
        for (part in study.parts) {
            checkpoint()
            if (!part.callsComplete) page.skip(part.dex, "partial_references")
            page.dynamicCalls += part.dynamicCalls
            part.methods(setOf(owner.hashCode())) { _, key, _ ->
                if (key.owner == owner && key.name == request.memberName &&
                    (request.descriptor == null || key.descriptor == request.descriptor)) roots.include(key)
            }
        }
        if (roots.isEmpty()) return
        load(roots)
        for (root in roots) enqueue(ValueFocus(root, root))
        for (level in 1..request.depth.coerceIn(1, 4)) {
            checkpoint()
            if (next.isEmpty()) break
            depth = level
            val current = next.toList()
            next.clear()
            expand(current.mapTo(linkedSetOf()) { it.method })
            for (focus in current) {
                charge()
                val body = bodies[focus.method]
                if (body != null) {
                    for (call in body.calls) invoke(focus, ValueInvocation(body, call), incoming = false)
                    for (item in body.fields) field(focus, FieldAccess(body, item))
                }
                for (site in callers[focus.method].orEmpty()) invoke(focus, site, incoming = true)
            }
        }
    }

    private fun load(keys: Set<MethodKey>) {
        val missing = keys - loaded
        val remaining = TRACE_METHODS - loaded.size
        if (missing.size > remaining) page.skip("dex", "trace_method_limit")
        val needed = missing.take(remaining).toSet()
        if (needed.isEmpty()) return
        loaded.addAll(needed)
        val hashes = needed.mapTo(hashSetOf()) { it.owner.hashCode() }
        val locations = linkedMapOf<MethodKey, ValueLocation>()
        val duplicate = hashSetOf<MethodKey>()
        for (part in study.parts) {
            checkpoint()
            part.methods(hashes) { id, key, flags ->
                if (flags == -1 || key !in needed) return@methods
                if (locations.put(key, ValueLocation(part.dex, id, key)) != null) {
                    duplicate.add(key)
                    page.ambiguous = true
                    page.skip(part.dex, "ambiguous_definition")
                }
            }
        }
        for (key in duplicate) locations.remove(key)
        decoder.decode(locations.values) { body ->
            bodies[body.location.key] = body
            for (call in body.calls) callers.getOrPut(call.target) { mutableListOf() }.add(ValueInvocation(body, call))
            for (field in body.fields) accesses.getOrPut(field.key) { mutableListOf() }.add(FieldAccess(body, field))
        }
    }

    private fun expand(frontier: Set<MethodKey>) {
        val fresh = frontier.filterTo(linkedSetOf()) { scanned.add(it) }
        if (fresh.isEmpty()) return
        val needCalls = depth < request.depth || request.section != "fields"
        val needFields = depth < request.depth || request.section == "fields" || request.section == "all"
        val keys = linkedSetOf<MethodKey>()
        val fields = linkedSetOf<MethodKey>()
        for (key in fresh) {
            val body = bodies[key] ?: continue
            if (needCalls) for (call in body.calls) {
                charge()
                if (call.target !in loaded) keys.include(call.target)
            }
            if (needFields) for (field in body.fields) {
                charge()
                if (scannedFields.add(field.key)) fields.include(field.key)
            }
        }
        val hashes = fresh.mapTo(hashSetOf()) { it.owner.hashCode() }
        val owners = fields.mapTo(linkedSetOf()) { it.owner }.take(fieldOwners)
        fieldOwners -= owners.size
        if (fields.any { it.owner !in owners }) page.skip("dex", "trace_field_limit")
        for (part in study.parts) {
            checkpoint()
            val selected = BooleanArray(part.count)
            fun select(id: Int) {
                if (selected[id]) return
                selected[id] = true
                val key = part.method(id)
                if (key !in loaded) keys.include(key)
            }
            fun scan(): Boolean {
                indexBytes -= part.bytes
                if (indexBytes >= 0) return true
                page.skip(part.dex, "trace_index_limit")
                return false
            }
            if (needCalls) {
                val ids = hashSetOf<Int>()
                part.methods(hashes) { id, key, _ -> if (key in fresh) ids.add(id) }
                if (ids.isNotEmpty() && scan()) part.sites(strings = false) { id, _, opcode, target, _ ->
                    if (opcode < 0xfa && target in ids) select(id)
                }
            }
            for (owner in owners) {
                if (!scan()) break
                val filter = request.copy(section = "field", className = owner, memberName = null, descriptor = null)
                part.references(filter) { id, _, _, _, key -> if (key != null && key in fields) select(id) }
            }
        }
        load(keys)
    }

    private fun emit(section: String, link: ValueLink, row: JsonObjectBuilder.() -> Unit) {
        if (request.section != "all" && request.section != section || !links.add(link)) return
        if (links.size > TRACE_MAX_EDGES) throw FlowStop("trace_edge_limit")
        page.add {
            put("rootDescriptor", link.root.descriptor)
            put("depth", depth)
            put("candidate", true)
            put("addressUnit", "code_unit")
            row()
        }
    }

    private fun invoke(focus: ValueFocus, site: ValueInvocation, incoming: Boolean) {
        charge()
        if (depth == request.depth && request.section == "fields") return
        val call = site.call
        val caller = site.body.location
        val callee = bodies[call.target]
        if (incoming && focus.context.isNotEmpty() && focus.context.last() != site) return
        val context = when {
            !incoming -> focus.context + site
            focus.context.isEmpty() -> emptyList()
            else -> focus.context.dropLast(1)
        }
        val parameters = callee?.parameters
        if (parameters != null && (parameters.size != call.arguments.size + (if (call.receiver == null) 0 else 1) ||
                (call.receiver != null) != (parameters.firstOrNull()?.kind == "receiver"))) {
            page.skip(caller.dex, "invoke_signature_mismatch")
            return
        }
        fun JsonObjectBuilder.callEvidence() {
            valueLocation(caller)
            put("address", call.address)
            put("opcode", call.opcode.toString())
            put("callee", buildJsonObject {
                if (callee == null) methodFields(call.target) else valueLocation(callee.location)
            })
            put("uncertainty", if (callee == null) "unresolved_body" else "declared_target_only")
        }
        fun argument(index: Int, actual: ValueOperand) {
            charge()
            val formal = parameters?.get(index + if (call.receiver == null) 0 else 1)
            if (focus.source != null && (if (incoming) formal != focus.source else focus.source !in actual.sources)) return
            if (formal == null) page.skip(caller.dex, "unresolved_parameter")
            emit("arguments", ValueLink(focus.root, site, index)) {
                callEvidence()
                put("kind", if (index < 0) "receiver" else "argument")
                put("evidence", if (formal == null) "invoke_operand" else "invoke_operand_to_entry_register")
                if (index >= 0) put("parameterIndex", index)
                if (formal != null) put("parameterRegister", formal.register)
                valueEvidence(actual)
            }
            if (incoming) for (source in actual.sources) enqueue(ValueFocus(focus.root, caller.key, source, false, context))
            else if (formal != null) enqueue(ValueFocus(focus.root, call.target, formal, true, context))
        }
        if ((depth < request.depth || request.section != "returns") && (focus.source == null || focus.forward != incoming)) {
            call.arguments.forEachIndexed(::argument)
            call.receiver?.let { argument(-1, it) }
        }
        if (depth == request.depth && request.section == "arguments") return
        val result = call.result ?: return
        if (focus.source != null && (focus.forward != incoming || !incoming && focus.source != result)) return
        if (callee == null) {
            page.skip(caller.dex, "unresolved_return")
            emit("returns", ValueLink(focus.root, site, -2)) {
                callEvidence()
                put("kind", "return")
                put("evidence", "invoke_move_result")
                put("resultAddress", result.address)
                put("resultRegister", result.register)
                put("unknown", true)
            }
            return
        }
        for (returned in callee.returns) {
            charge()
            if (incoming && focus.source != null && focus.source !in returned.sources) continue
            emit("returns", ValueLink(focus.root, site, -2 - returned.address)) {
                callEvidence()
                put("kind", "return")
                put("evidence", "return_to_invoke_move_result")
                put("resultAddress", result.address)
                put("resultRegister", result.register)
                put("returnAddress", returned.address)
                valueEvidence(returned)
            }
            if (incoming) enqueue(ValueFocus(focus.root, caller.key, result, true, context))
            else for (source in returned.sources) enqueue(ValueFocus(focus.root, call.target, source, false, context))
        }
    }

    private fun field(focus: ValueFocus, site: FieldAccess) {
        charge()
        if (depth == request.depth && request.section != "fields" && request.section != "all") return
        val field = site.field
        val writing = field.write != null
        if (focus.source != null && (writing != focus.forward ||
                if (writing) focus.source !in field.write!!.sources else focus.source != field.read)) return
        fun JsonObjectBuilder.access(access: FieldAccess) {
            val item = access.field
            valueLocation(access.body.location)
            put("address", item.address)
            put("opcode", item.opcode.toString())
            if (item.instance != null) put("instanceRegister", item.instance)
            if (item.write != null) valueEvidence(item.write)
            else {
                put("register", item.read!!.register)
                put("width", item.read.width)
            }
        }
        fun report(other: FieldAccess?) {
            val link = if (writing || other == null) ValueLink(focus.root, site, 0, other) else ValueLink(focus.root, other, 0, site)
            emit("fields", link) {
                put("kind", if (writing) "field_write" else "field_read")
                put("evidence", if (other == null) "field_operand" else "same_declared_field")
                put("field", buildJsonObject { methodFields(field.key) })
                put("uncertainty", if (field.instance == null) "order_unknown" else "instance_alias_and_order_unknown")
                access(site)
                if (other != null) put("related", buildJsonObject { access(other) })
            }
        }
        var paired = false
        for (other in accesses[field.key].orEmpty()) {
            charge()
            if (writing == (other.field.write != null) || (field.instance == null) != (other.field.instance == null)) continue
            paired = true
            report(other)
            val key = other.body.location.key
            if (writing) enqueue(ValueFocus(focus.root, key, other.field.read!!, true))
            else for (source in other.field.write!!.sources) enqueue(ValueFocus(focus.root, key, source, false))
        }
        if (!paired) report(null)
    }
}
