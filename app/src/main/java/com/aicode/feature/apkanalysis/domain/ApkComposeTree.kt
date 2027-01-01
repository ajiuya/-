package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val COMPOSER_TYPE = "Landroidx/compose/runtime/Composer;"
private const val COMPOSER_IMPL = "Landroidx/compose/runtime/ComposerImpl;"
private const val COMPOSABLE = "Landroidx/compose/runtime/Composable;"
private const val COMPOSABLE_LAMBDA = "Landroidx/compose/runtime/internal/ComposableLambda;"
private const val LAMBDA_FACTORIES = "Landroidx/compose/runtime/internal/ComposableLambdaKt;"
private const val FUNCTION_TYPE = "Lkotlin/jvm/functions/Function"
private const val MAX_COMPOSE_EDGES = 32_768
private const val MAX_COMPOSE_NODES = 24_576

internal data class UiSite(val caller: Int, val address: Int, val opcode: Int, val target: MethodKey) {
    val static get() = opcode == 0x71 || opcode == 0x77
}

internal class UiFlowBudget(var units: Int = 1_500_000, var methods: Int = 4096, var sites: Int = 16_384)

internal class UiOrigin(val address: Int, val register: Int, val instruction: Instruction, val producer: Int?) {
    val reference get() = (instruction as? ReferenceInstruction)?.reference
}

internal class UiArguments(val graph: MethodFlow, flow: RegisterFlow) {
    private val uses = flow.uses.groupBy { it.address }

    fun origin(address: Int, operand: Int): UiOrigin? {
        val argument = uses[address]?.singleOrNull { it.operand == operand && (it.kind == "argument" || it.kind == "instance") }
            ?: return null
        var use = argument
        repeat(24) {
            if (use.unknown || use.ambiguous) return null
            val definition = use.links.singleOrNull() ?: return null
            val at = definition.address ?: return null
            val instruction = graph.instructions.getValue(at)
            when (instruction.opcode) {
                Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16,
                Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16, Opcode.CHECK_CAST ->
                    use = uses[at]?.singleOrNull { it.kind == "operand" } ?: return null
                else -> return UiOrigin(at, argument.register, instruction, definition.producer)
            }
        }
        return null
    }
}

internal fun ApkStudy.uiArguments(
    part: DexAnalysisIndex, calls: Map<Int, List<UiSite>>, budget: UiFlowBudget, visit: (UiSite, UiArguments) -> Unit,
) {
    if (calls.isEmpty()) return
    val owners = calls.keys.mapTo(hashSetOf()) { part.method(it).owner.dexDescriptor() }
    readUiDex(part) { dex ->
        var scanned = 0
        for ((i, cls) in dex.classes.withIndex()) {
            if (i % 64 == 0) checkpoint()
            if (cls.type !in owners) continue
            for (method in cls.methods) {
                if (scanned++ % 128 == 0) checkpoint()
                if (scanned > 65_536) throw ApkLimitExceeded()
                val sites = calls[method.methodIndex] ?: continue
                val code = method.implementation ?: throw InvalidApk()
                if (code.instructionsSize !in 1..32_768) { page.skip(part.dex, "ui_method_limit"); continue }
                budget.units -= code.instructionsSize
                if (--budget.methods < 0 || budget.units < 0) { page.skip(part.dex, "ui_flow_limit"); return@readUiDex }
                try {
                    val graph = buildFlow(code, checkpoint) { throw InvalidApk() }
                    val flow = RegisterFlow(graph, checkpoint)
                    flow.resolve()
                    val arguments = UiArguments(graph, flow)
                    for ((n, site) in sites.withIndex()) {
                        if (n % 64 == 0) checkpoint()
                        visit(site, arguments)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (stop: FlowStop) {
                    page.skip(part.dex, "ui_${stop.reason}")
                } catch (_: InvalidApk) {
                    page.skip(part.dex, "invalid_ui_flow")
                } catch (_: ApkLimitExceeded) {
                    page.skip(part.dex, "ui_method_limit")
                }
            }
        }
    }
}

private data class ComposeNode(
    val method: MethodKey, val dex: String, val id: Int, val kind: String, val evidence: String,
)

private data class ComposeEdge(
    val from: ComposeNode, val site: UiSite, val to: MethodKey, val evidence: String,
    val parameter: Int? = null, val origin: Int? = null, val register: Int? = null, val wrapper: Int? = null,
)

private fun String.functionArity(): Int? {
    if (!startsWith(FUNCTION_TYPE) || !endsWith(';')) return null
    return substring(FUNCTION_TYPE.length, lastIndex).toIntOrNull()?.takeIf { it in 0..22 }
}

private fun MethodKey.composerAbi(mappedImpl: Boolean = false): Boolean {
    val type = if (mappedImpl) COMPOSER_IMPL else COMPOSER_TYPE
    if (name.startsWith('<') || type !in descriptor || owner == "androidx.compose.runtime.internal.ComposableLambdaKt") return false
    val params = descriptor.uiParameters()
    val index = params.lastIndexOf(type)
    return index >= 0 && index < params.lastIndex && (index + 1..params.lastIndex).all { params[it] == "I" }
}

private fun MethodKey.contentHost(): Boolean = when (owner) {
    "androidx.activity.compose.ComponentActivityKt" -> {
        val args = "Landroidx/activity/ComponentActivity;Landroidx/compose/runtime/CompositionContext;${FUNCTION_TYPE}2;"
        name == "setContent" && descriptor == "($args)V" ||
            name == "setContent\$default" && descriptor == "(${args}ILjava/lang/Object;)V"
    }
    "androidx.compose.ui.platform.ComposeView", "androidx.compose.runtime.Composition" ->
        name == "setContent" && descriptor == "(${FUNCTION_TYPE}2;)V"
    else -> false
}

private fun UiArguments.unwrapLambda(at: Int, aliases: R8Aliases): UiOrigin? {
    val call = graph.instructions[at] as? ReferenceInstruction ?: return null
    if (call.opcode != Opcode.INVOKE_STATIC && call.opcode != Opcode.INVOKE_STATIC_RANGE) return null
    val reference = call.reference as? MethodReference ?: return null
    if (aliases.descriptor(reference.definingClass) != LAMBDA_FACTORIES ||
        aliases.descriptor(reference.returnType) != COMPOSABLE_LAMBDA) return null
    val factory = aliases.method(MethodKey(methodDescriptorToName(reference.definingClass) ?: return null,
        reference.name, reference.descriptor()))
    val objectType = "Ljava/lang/Object;"
    val slot = when (factory.name) {
        "rememberComposableLambda" -> if (factory.descriptor == "(IZ$objectType${COMPOSER_TYPE}I)$COMPOSABLE_LAMBDA") 2 else return null
        "composableLambdaInstance" -> if (factory.descriptor == "(IZ$objectType)$COMPOSABLE_LAMBDA") 2 else return null
        "composableLambda" -> if (factory.descriptor == "(${COMPOSER_TYPE}IZ$objectType)$COMPOSABLE_LAMBDA") 3 else return null
        else -> return null
    }
    return origin(at, slot)
}

private class Composition(private val study: ApkStudy) {
    private val page = study.page
    private val request = study.request
    private val checkpoint = study.checkpoint
    private val aliases = study.aliases
    private val owners = request.className?.let(aliases::compiledNames)

    private fun abiEvidence(key: MethodKey, typed: MethodKey): String? {
        if (typed.composerAbi()) return "composer_and_changed_mask"
        if (typed.descriptor == key.descriptor || !typed.composerAbi(mappedImpl = true)) return null
        val composer = key.descriptor.uiParameters().lastOrNull { it != "I" } ?: return null
        return if (composer != COMPOSER_IMPL && aliases.descriptor(composer) == COMPOSER_IMPL)
            "mapped_composer_impl_mask_candidate" else null
    }

    private val nodes = linkedMapOf<MethodKey, ComposeNode>()
    private val duplicates = hashSetOf<MethodKey>()
    private val lambdas = hashMapOf<String, MutableList<MethodKey>>()
    private val edges = linkedMapOf<MethodKey, MutableList<ComposeEdge>>()
    private val budget = UiFlowBudget()
    private var remaining = MAX_COMPOSE_EDGES
    private var chars = 5_000_000
    private var methods = 350_000
    private var argumentChecks = 65_536

    private fun define(key: MethodKey, dex: String, id: Int, kind: String, evidence: String) {
        if (!key.uiSymbol()) { page.skip(dex, "unsupported_compose_symbol"); return }
        val previous = nodes[key]
        if (previous != null && (previous.dex != dex || previous.id != id)) {
            duplicates.add(key)
            page.ambiguous = true
            return
        }
        if (previous == null) {
            chars -= key.owner.length + key.name.length + key.descriptor.length
            if (nodes.size >= MAX_COMPOSE_NODES || chars < 0) { page.budgetReached = true; return }
        }
        nodes[key] = ComposeNode(key, dex, id, kind, evidence)
    }

    fun declarations(part: DexAnalysisIndex) {
        if (!part.callsComplete) page.skip(part.dex, "partial_invokes")
        page.dynamicCalls += part.dynamicCalls
        val lambdaClasses = hashSetOf<String>()
        val functionInterfaces = hashMapOf<String, String?>()
        part.relations { owner, parent, iface ->
            val type = aliases.owner(parent)
            if (!iface && type == "kotlin.jvm.internal.Lambda") lambdaClasses.add(owner)
            if (iface && type.startsWith("kotlin.jvm.functions.Function") && type.dexDescriptor().functionArity() != null) {
                lambdaClasses.add(owner)
                if (study.mapping != null) functionInterfaces[owner] = if (owner in functionInterfaces) null else parent
            }
        }
        part.methods { id, key, flags ->
            if (key.name.startsWith('<') || flags and 0x40 != 0) return@methods
            val typed = aliases.types(key)
            val abi = abiEvidence(key, typed)
            val lambda = key.owner in lambdaClasses && flags and 8 == 0 && (key.name == "invoke" ||
                abi != null && aliases.method(key).name == "invoke" || functionInterfaces[key.owner]?.let { parent ->
                    aliases.method(key.copy(owner = parent)).name == "invoke"
                } == true)
            if (abi == null && !lambda) return@methods
            val reason = when {
                lambda && abi == "composer_and_changed_mask" -> "function_class_and_composer_mask"
                abi != null -> abi
                else -> "function_class_invoke"
            }
            define(key, part.dex, id, if (lambda) "lambda" else "component", reason)
        }
        if (methods < 0) return
        study.readUiDex(part) { dex ->
            for ((i, cls) in dex.classes.withIndex()) {
                if (i % 128 == 0) checkpoint()
                for (method in cls.methods) {
                    if (--methods < 0) throw ApkLimitExceeded()
                    if (methods % 256 == 0) checkpoint()
                    if (method.accessFlags and 0x40 != 0) continue
                    val annotations = method.annotations
                    if (annotations.size > 128) throw ApkLimitExceeded()
                    if (annotations.none { aliases.descriptor(it.type) == COMPOSABLE }) continue
                    val key = method.codeKey(methodDescriptorToName(cls.type) ?: throw InvalidApk())
                    if (key.name.startsWith('<')) continue
                    val existing = nodes[key]
                    define(key, part.dex, method.methodIndex, existing?.kind ?: "component",
                        if (aliases.types(key).composerAbi()) "composable_annotation_and_composer_mask" else "composable_annotation")
                }
            }
        }
    }

    fun calls(parts: List<DexAnalysisIndex>) {
        for ((key, node) in nodes) {
            if (node.kind == "lambda" && key !in duplicates) lambdas.getOrPut(key.owner) { mutableListOf() }.add(key)
        }
        for (part in parts) {
            checkpoint()
            val byCaller = linkedMapOf<Int, MutableList<UiSite>>()
            val callers = arrayOfNulls<ComposeNode>(part.count)
            val known = BooleanArray(part.count)
            val targets = arrayOfNulls<MethodKey>(part.count)
            val hosts = BooleanArray(part.count)
            val functions = BooleanArray(part.count)
            part.methods { id, method, _ -> callers[id] = nodes[method]?.takeIf { it.dex == part.dex && method !in duplicates } }
            part.sites(strings = false) { id, pc, op, target, _ ->
                if (remaining < 0 || op >= 0xfa) return@sites
                if (!known[target]) {
                    known[target] = true
                    val key = part.method(target)
                    val typed = aliases.types(key)
                    hosts[target] = when (typed.owner) {
                        "androidx.activity.compose.ComponentActivityKt", "androidx.compose.ui.platform.ComposeView",
                        "androidx.compose.runtime.Composition" -> aliases.method(key).contentHost()
                        else -> false
                    }
                    functions[target] = typed.owner.startsWith("kotlin.jvm.functions.Function") &&
                        typed.owner.dexDescriptor().functionArity() != null && aliases.method(key).name == "invoke"
                    if (hosts[target] || functions[target] || key in nodes || abiEvidence(key, typed) != null) {
                        if (key.uiSymbol()) targets[target] = key else page.skip(part.dex, "unsupported_compose_symbol")
                    }
                }
                val callee = targets[target] ?: return@sites
                if (callers[id] == null && hosts[target]) {
                    val host = part.method(id)
                    define(host, part.dex, id, "host", "set_content_signature")
                    callers[id] = nodes[host]?.takeUnless { host in duplicates }
                }
                val caller = callers[id] ?: return@sites
                if (caller.evidence == "function_class_invoke" && (functions[target] || nodes[callee]?.evidence == "function_class_invoke")) return@sites
                val call = UiSite(id, pc, op, callee)
                if (!functions[target]) {
                    val evidence = if (hosts[target]) "declared_set_content" else "declared_invoke"
                    add(ComposeEdge(caller, call, callee, evidence))
                }
                val signature = aliases.descriptor(callee.descriptor)
                if (functions[target] || FUNCTION_TYPE in signature || COMPOSABLE_LAMBDA in signature) {
                    if (--budget.sites < 0) { page.budgetReached = true; return@sites }
                    byCaller.getOrPut(id) { mutableListOf() }.add(call)
                }
            }
            study.uiArguments(part, byCaller, budget) { call, flow ->
                if (argumentChecks <= 0 || remaining < 0) { page.budgetReached = true; return@uiArguments }
                val caller = callers[call.caller] ?: return@uiArguments
                val target = aliases.types(call.target)
                if (!call.static && target.owner.dexDescriptor().functionArity() != null && aliases.method(call.target).name == "invoke") {
                    bind(caller, call, flow, -1, target.owner.dexDescriptor())
                } else for ((index, type) in target.descriptor.uiParameters().withIndex()) {
                    if (--argumentChecks < 0) { page.budgetReached = true; break }
                    if (type.functionArity() != null || type == COMPOSABLE_LAMBDA) bind(caller, call, flow, index, type)
                }
            }
            if (remaining < 0) break
        }
    }

    private fun add(edge: ComposeEdge) {
        if (--remaining < 0) { page.budgetReached = true; return }
        if (edge.from.method.descriptor.length + edge.to.descriptor.length > 13_312) {
            page.skip(edge.from.dex, "compose_signature_limit")
            return
        }
        edges.getOrPut(edge.from.method) { mutableListOf() }.add(edge)
    }

    private fun bind(caller: ComposeNode, call: UiSite, flow: UiArguments, index: Int, type: String) {
        val slot = if (call.static) index else index + 1
        fun unresolved() = page.skip(caller.dex, "unresolved_lambda_dispatch")
        val argument = flow.origin(call.address, slot) ?: return unresolved()
        val wrapper = argument.producer
        val origin = if (wrapper == null) argument else flow.unwrapLambda(wrapper, aliases) ?: return unresolved()
        val raw = when (origin.instruction.opcode) {
            Opcode.NEW_INSTANCE -> (origin.reference as? TypeReference)?.type
            Opcode.SGET_OBJECT -> (origin.reference as? FieldReference)?.type
            Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST -> {
                if ((origin.instruction as? NarrowLiteralInstruction)?.narrowLiteral == 0) return
                null
            }
            else -> null
        }
        val name = raw?.let(::methodDescriptorToName) ?: return unresolved()
        val arity = type.functionArity()
        val candidates = lambdas[name].orEmpty()
        if (candidates.size > 16) { page.skip(caller.dex, "lambda_overload_limit"); return }
        val target = candidates.singleOrNull { arity == null || it.descriptor.uiParameters().size == arity } ?: return unresolved()
        val evidence = when {
            index < 0 -> "function_receiver_definition"
            wrapper != null -> "composable_lambda_factory_argument"
            else -> "function_argument_definition"
        }
        add(ComposeEdge(caller, call, target, evidence, index, origin.address, argument.register, wrapper))
    }

    fun output() {
        if (nodes.values.none { it.evidence != "function_class_invoke" }) {
            page.unrecognized("compose_abi_unavailable")
            return
        }
        val selected = linkedSetOf<MethodKey>()
        fun select(hosts: Boolean) {
            for ((key, node) in nodes) {
                if (hosts != (node.kind == "host") || node.evidence == "function_class_invoke" || key in duplicates) continue
                if (owners != null && key.owner !in owners) continue
                if (!key.owner.contains(request.query, true) && !key.name.contains(request.query, true) &&
                    !aliases.owner(key.owner).contains(request.query, true) && !aliases.method(key).name.contains(request.query, true)) continue
                selected.add(key)
            }
        }
        select(true)
        select(false)
        val roots = selected.toMutableSet()
        for (key in selected) for (edge in edges[key].orEmpty()) roots.remove(edge.to)
        val attached = hashSetOf<MethodKey>()
        fun attach(start: MethodKey) {
            val pending = ArrayDeque<MethodKey>()
            pending.add(start)
            while (pending.isNotEmpty()) {
                val key = pending.removeFirst()
                if (!attached.add(key)) continue
                checkpoint()
                for (edge in edges[key].orEmpty()) if (edge.to in selected) pending.add(edge.to)
            }
        }
        for (root in roots) attach(root)
        for (key in selected) if (key !in attached) { roots.add(key); attach(key) }
        var expansionBudget = 65_536
        for (root in roots) {
            checkpoint()
            val visited = hashSetOf(root)
            val node = nodes.getValue(root)
            page.add {
                put("kind", node.kind)
                put("depth", 0)
                put("evidence", node.evidence)
                put("dex", node.dex)
                put("methodIndex", node.id)
                methodFields(root)
                mappedMethod(root, aliases)
            }
            var frontier = listOf(root)
            for (level in 1..request.depth) {
                val next = mutableListOf<MethodKey>()
                for (key in frontier) for (edge in edges[key].orEmpty()) {
                    if (--expansionBudget < 0) { page.budgetReached = true; return }
                    checkpoint()
                    val target = nodes[edge.to]?.takeUnless { edge.to in duplicates }
                    val seen = !visited.add(edge.to)
                    if (!seen && target != null) next.add(edge.to)
                    page.add {
                        put("kind", when (edge.parameter) { null -> "call"; -1 -> "lambda_receiver"; else -> "lambda_argument" })
                        put("depth", level)
                        put("rootDex", node.dex)
                        put("rootMethodIndex", node.id)
                        put("dex", edge.from.dex)
                        put("methodIndex", edge.from.id)
                        put("caller", buildJsonObject { methodFields(key); mappedMethod(key, aliases) })
                        put("address", edge.site.address)
                        put("opcode", dexOpcode(edge.site.opcode, "040")?.mnemonic)
                        put("callee", buildJsonObject { methodFields(edge.to); mappedMethod(edge.to, aliases) })
                        put("evidence", edge.evidence)
                        put("targetKind", target?.kind ?: if (edge.evidence == "declared_set_content") "content_api" else "component_candidate")
                        put("targetEvidence", target?.evidence ?: abiEvidence(edge.to, aliases.types(edge.to)) ?: "signature_only")
                        put("targetDex", target?.dex)
                        put("targetMethodIndex", target?.id)
                        put("seen", seen)
                        if (edge.to in duplicates) put("ambiguous", true)
                        if (edge.parameter != null) {
                            put("invokeClass", edge.site.target.owner)
                            put("invokeName", edge.site.target.name)
                            if (edge.parameter >= 0) put("parameterIndex", edge.parameter)
                            put("argumentRegister", edge.register)
                            put("originAddress", edge.origin)
                            if (edge.wrapper != null) put("factoryAddress", edge.wrapper)
                        }
                    }
                }
                if (next.isEmpty()) break
                frontier = next
            }
        }
    }
}

internal fun ApkStudy.composeTree() {
    checkpoint()
    val tree = Composition(this)
    for (part in parts) tree.declarations(part)
    tree.calls(parts)
    tree.output()
}
