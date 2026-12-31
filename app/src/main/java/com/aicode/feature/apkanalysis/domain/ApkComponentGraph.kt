package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MANIFEST_ENTRY = "AndroidManifest.xml"
private const val COMPONENT_NS = "http://schemas.android.com/apk/res/android"
private val componentTags = setOf("activity", "activity-alias", "service", "receiver", "provider")
private val filterDataKeys = setOf("scheme", "host", "port", "path", "pathPrefix", "pathPattern", "pathSuffix",
    "pathAdvancedPattern", "mimeType", "mimeGroup", "ssp", "sspPrefix", "sspPattern", "sspSuffix", "sspAdvancedPattern")

private data class Endpoint(val name: String, val type: String, val index: Int, val target: String?) {
    fun matches(query: String) = name.contains(query, true) || target?.contains(query, true) == true
}

private fun ApkManifestElement.componentLiteral(name: String, namespace: String? = COMPONENT_NS): String? =
    attributes.singleOrNull { it.namespace == namespace && it.name == name }?.takeIf { it.referenceId == null }?.value?.takeIf {
        it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) &&
            !it.startsWith('@') && !it.startsWith('?') && !it.startsWith("typed(")
    }

internal fun AnalysisPage.componentGraph(
    file: File, archive: ApkArchive, parts: List<DexAnalysisIndex>, checkpoint: () -> Unit,
) {
    checkpoint()
    val xml = archive.binaryManifest
    val pkg = xml?.elements?.firstOrNull()?.takeIf { it.name == "manifest" && it.namespace == null }?.componentLiteral("package", null)
    if (xml == null || pkg == null) {
        skip(MANIFEST_ENTRY, "unreadable_manifest")
        return
    }
    val endpoints = declaredEndpoints(xml.elements, pkg, checkpoint)
    if (request.section == "manifest" || parts.isEmpty() || endpoints.isEmpty()) return
    val budget = NavigationBudget()
    ZipFile(file).use { zip ->
        for ((partIndex, part) in parts.withIndex()) {
            checkpoint()
            if (!part.callsComplete) skip(part.dex, "partial_references")
            if (part.dynamicCalls != 0) skip(part.dex, "unresolved_invoke_custom")
            val operations = arrayOfNulls<NavigationOp>(part.count)
            val setters = BooleanArray(part.count)
            val launches = BooleanArray(part.count)
            part.sites(strings = false) { caller, _, _, target, _ ->
                val op = operations[target] ?: part.method(target).navigationOp().also { operations[target] = it }
                if (op.delivery != null) launches[caller] = true
                else if (op != NavigationOp.OTHER && op != NavigationOp.FLUENT) setters[caller] = true
            }
            val table by lazy {
                val entry = archive.dex.first { it.file.path == part.dex }
                val bytes = zip.entryBuffer(entry.file, requireNotNull(file.parentFile), checkpoint)
                DexMethodTable.open(bytes, DexMethodBudget(charsRemaining = 1_000_000), checkpoint) ?: throw InvalidApk()
            }
            for (id in launches.indices) {
                if (id % 256 == 0) checkpoint()
                if (!launches[id] || !setters[id]) continue
                val body = table.codeItem(part.codeOffset(id), checkpoint) { budget.handlers -= it; budget.handlers >= 0 }
                if (budget.handlers < 0 || body != null && body.size > budget.units) {
                    skip(part.dex, "navigation_scan_limit")
                    val resume = parts.getOrNull(partIndex + 1)
                    if (resume != null) nextDex = archive.dex.indexOfFirst { it.file.path == resume.dex }.takeIf { it > request.startDex }
                    return
                }
                if (body == null || body.size !in 1..524_288 || body.registers > 4096) {
                    skip(part.dex, if (body == null) "invalid_code" else "navigation_method_limit")
                    continue
                }
                budget.units -= body.size
                val caller = part.method(id)
                val scan = IntentScan(table, pkg, endpoints, operations, body, caller.descriptor)
                val complete = scan.visit(checkpoint) { edge, pc, register, target ->
                    if (!edge.endpoint.matches(request.query) && !caller.owner.contains(request.query, true)) return@visit
                    add {
                        put("kind", "navigation_candidate")
                        put("evidence", "intramethod_explicit_intent_register")
                        put("dex", part.dex)
                        put("methodIndex", id)
                        methodFields(caller)
                        put("targetClassName", edge.endpoint.name)
                        put("componentType", edge.endpoint.type)
                        put("manifestIndex", edge.endpoint.index)
                        if (edge.endpoint.target != null) put("targetActivity", edge.endpoint.target)
                        put("literalAddress", edge.literal)
                        put("literalOpcode", dexOpcode(body.word(edge.literal) and 255, table.header.version)?.mnemonic)
                        put("intentAddress", edge.setter)
                        put("intentMethod", part.method(body.word(edge.setter + 1)).name)
                        if (edge.component != null) put("componentAddress", edge.component)
                        put("address", pc)
                        put("intentRegister", register)
                        val call = part.method(target)
                        put("calleeClass", call.owner)
                        put("calleeName", call.name)
                        put("calleeDescriptor", call.descriptor)
                        put("dispatchEvidence", "declared_signature_only")
                    }
                }
                if (table.exhausted) {
                    skip(part.dex, "navigation_text_limit")
                    break
                }
                if (!complete || !table.complete) skip(part.dex, "partial_intent_flow")
            }
        }
    }
}

private fun AnalysisPage.declaredEndpoints(
    nodes: List<ApkManifestElement>, pkg: String, checkpoint: () -> Unit,
): Map<String, Endpoint> {
    val endpoints = linkedMapOf<String, Endpoint>()
    val duplicates = hashSetOf<String>()
    val show = request.section != "navigation" && request.startDex == 0
    fun qualified(name: String?): String? {
        return when {
            name == null -> null
            name.startsWith('.') -> pkg + name
            '.' !in name -> "$pkg.$name"
            else -> name
        }?.takeIf { it.length <= 512 }
    }
    var application = false
    var current: Endpoint? = null
    for ((i, node) in nodes.withIndex()) {
        if (i % 128 == 0) checkpoint()
        if (node.depth == 1) application = node.name == "application" && node.namespace == null
        if (node.depth <= 2) current = null
        if (!application || node.namespace != null) continue
        if (node.depth == 2 && node.name in componentTags) {
            val name = qualified(node.componentLiteral("name"))
            if (name == null) {
                skip(MANIFEST_ENTRY, "unresolved_component_name")
                continue
            }
            val target = if (node.name == "activity-alias") qualified(node.componentLiteral("targetActivity")) else null
            val item = Endpoint(name, node.name, i, target)
            current = item
            if (endpoints.put(name, item) != null) {
                duplicates.add(name)
                skip(MANIFEST_ENTRY, "duplicate_component")
            }
            if (show && item.matches(request.query)) add {
                put("kind", "component")
                put("evidence", "manifest_declaration")
                put("index", i)
                put("componentType", item.type)
                put("name", item.name)
                if (item.type == "activity-alias") put("targetActivity", target)
            }
        } else if (node.depth == 3 && node.name == "intent-filter" && current != null && show && current.matches(request.query)) {
            intentFilter(nodes, current, i, checkpoint)
        }
    }
    for (name in duplicates) endpoints.remove(name)
    val iterator = endpoints.values.iterator()
    while (iterator.hasNext()) {
        checkpoint()
        val item = iterator.next()
        if (item.type == "activity-alias" && (item.target == null || endpoints[item.target]?.type != "activity")) {
            skip(MANIFEST_ENTRY, "unresolved_alias_target")
            iterator.remove()
        }
    }
    return endpoints
}

private fun AnalysisPage.intentFilter(
    nodes: List<ApkManifestElement>, owner: Endpoint, index: Int, checkpoint: () -> Unit,
) {
    val actions = mutableListOf<String>()
    val categories = mutableListOf<String>()
    val data = mutableListOf<JsonObject>()
    var left = 4096
    var truncated = false
    for (i in index + 1 until nodes.size) {
        if (i % 64 == 0) checkpoint()
        val node = nodes[i]
        if (node.depth <= 3) break
        if (node.depth != 4 || node.namespace != null) continue
        left -= node.attributes.sumOf { it.value.length + it.name.length } + 1
        if (left < 0 || actions.size + categories.size + data.size >= 128) {
            skip(MANIFEST_ENTRY, "filter_detail_limit")
            truncated = true
            break
        }
        when (node.name) {
            "action", "category" -> {
                val value = node.componentLiteral("name")
                if (value == null) skip(MANIFEST_ENTRY, "unresolved_filter_name")
                else if (node.name == "action") actions.add(value) else categories.add(value)
            }
            "data" -> data.add(buildJsonObject {
                for (attr in node.attributes) if (attr.namespace == COMPONENT_NS && attr.name in filterDataKeys) {
                    if (attr.referenceId == null) put(attr.name, attr.value)
                    else this@intentFilter.skip(MANIFEST_ENTRY, "unresolved_filter_data")
                }
            })
            else -> skip(MANIFEST_ENTRY, "unsupported_filter_element")
        }
    }
    add {
        put("kind", "intent_filter")
        put("evidence", "manifest_declaration")
        put("name", owner.name)
        put("componentIndex", owner.index)
        put("index", index)
        put("actions", JsonArray(actions.map(::JsonPrimitive)))
        put("categories", JsonArray(categories.map(::JsonPrimitive)))
        put("data", JsonArray(data))
        put("truncated", truncated)
    }
}

private class NavigationBudget(var units: Int = 2_000_000, var handlers: Int = 100_000)
private const val INTENT = "Landroid/content/Intent;"
private const val CONTEXT = "Landroid/content/Context;"
private const val CLASS = "Ljava/lang/Class;"
private const val STRING = "Ljava/lang/String;"
private const val BUNDLE = "Landroid/os/Bundle;"
private const val COMPONENT = "Landroid/content/ComponentName;"
private enum class NavigationOp(val delivery: String? = null, val words: Int = 0) {
    OTHER, FLUENT, CONSTRUCT, CONSTRUCT_URI, SET_CLASS, SET_NAME, SET_PAIR,
    COMPONENT_CLASS, COMPONENT_NAME, COMPONENT_PAIR, SET_COMPONENT,
    ACTIVITY("activity", 2), ACTIVITY_OPTIONS("activity", 3), ACTIVITY_RESULT_OPTIONS("activity", 4),
    SERVICE("service", 2), BIND("service", 4), RECEIVER("receiver", 2), BROADCAST_PERMISSION("receiver", 3),
}

private val intentMutators = setOf("putExtra", "putExtras", "addFlags", "setFlags", "setAction", "setData", "setType",
    "setDataAndType", "addCategory", "setClipData", "setSourceBounds", "replaceExtras")

private fun MethodKey.navigationOp(): NavigationOp = when {
    owner == "android.content.Intent" -> when {
        name == "<init>" && descriptor == "($CONTEXT$CLASS)V" -> NavigationOp.CONSTRUCT
        name == "<init>" && descriptor == "(${STRING}Landroid/net/Uri;$CONTEXT$CLASS)V" -> NavigationOp.CONSTRUCT_URI
        name == "setClass" && descriptor == "($CONTEXT$CLASS)$INTENT" -> NavigationOp.SET_CLASS
        name == "setClassName" && descriptor == "($CONTEXT$STRING)$INTENT" -> NavigationOp.SET_NAME
        name == "setClassName" && descriptor == "($STRING$STRING)$INTENT" -> NavigationOp.SET_PAIR
        name == "setComponent" && descriptor == "($COMPONENT)$INTENT" -> NavigationOp.SET_COMPONENT
        name in intentMutators && descriptor.endsWith(")$INTENT") -> NavigationOp.FLUENT
        else -> NavigationOp.OTHER
    }
    owner == "android.content.ComponentName" && name == "<init>" -> when (descriptor) {
        "($CONTEXT$CLASS)V" -> NavigationOp.COMPONENT_CLASS
        "($CONTEXT$STRING)V" -> NavigationOp.COMPONENT_NAME
        "($STRING$STRING)V" -> NavigationOp.COMPONENT_PAIR
        else -> NavigationOp.OTHER
    }
    name == "startActivity" && descriptor == "($INTENT)V" -> NavigationOp.ACTIVITY
    name == "startActivity" && descriptor == "($INTENT$BUNDLE)V" -> NavigationOp.ACTIVITY_OPTIONS
    name == "startActivityForResult" && descriptor == "(${INTENT}I)V" -> NavigationOp.ACTIVITY_OPTIONS
    name == "startActivityForResult" && descriptor == "(${INTENT}I$BUNDLE)V" -> NavigationOp.ACTIVITY_RESULT_OPTIONS
    (name == "startService" || name == "startForegroundService") && descriptor == "($INTENT)$COMPONENT" -> NavigationOp.SERVICE
    name == "bindService" && descriptor == "(${INTENT}Landroid/content/ServiceConnection;I)Z" -> NavigationOp.BIND
    name == "sendBroadcast" && descriptor == "($INTENT)V" -> NavigationOp.RECEIVER
    (name == "sendBroadcast" || name == "sendOrderedBroadcast") && descriptor == "($INTENT$STRING)V" -> NavigationOp.BROADCAST_PERMISSION
    else -> NavigationOp.OTHER
}

private data class ExplicitRoute(val endpoint: Endpoint, val literal: Int, val setter: Int, val component: Int? = null)
private sealed interface IntentValue
private data class RouteLiteral(val name: String, val address: Int, val isClass: Boolean) : IntentValue
private class RouteObject(val isComponent: Boolean, var route: ExplicitRoute? = null) : IntentValue

private class IntentScan(
    private val table: DexMethodTable, private val pkg: String, private val endpoints: Map<String, Endpoint>,
    private val operations: Array<NavigationOp?>, private val body: DexCodeItem, private val descriptor: String,
) {
    private val values = hashMapOf<Int, IntentValue>()
    private var result: RouteObject? = null
    private var complete = true

    private fun assign(reg: Int, value: IntentValue?) {
        if (reg >= body.registers) complete = false
        else if (value == null) values.remove(reg) else values[reg] = value
    }

    private fun seedParameters(): Boolean {
        val intents = mutableListOf<Int>()
        var words = 0
        var index = 1
        while (descriptor.getOrNull(index) != ')') {
            val first = descriptor.getOrNull(index) ?: return false
            if (descriptor.startsWith(INTENT, index)) intents.add(words)
            words += if (first == 'J' || first == 'D') 2 else 1
            while (descriptor.getOrNull(index) == '[') index++
            if (descriptor.getOrNull(index) == 'L') {
                index = descriptor.indexOf(';', index)
                if (index < 0) return false
            }
            index++
        }
        if (body.ins - words !in 0..1) return false
        for (offset in intents) assign(body.registers - words + offset, RouteObject(false))
        return true
    }

    private fun branchTargets(checkpoint: () -> Unit): BooleanArray? {
        val targets = BooleanArray(body.size)
        var pc = 0
        var steps = 0
        var switchBudget = body.size
        fun intAt(at: Int) = body.word(at) or (body.word(at + 1) shl 16)
        fun mark(delta: Int): Boolean {
            if (delta !in -pc until body.size - pc) return false
            targets[pc + delta] = true
            return true
        }
        while (pc < body.size) {
            if (steps++ % 256 == 0) checkpoint()
            val first = body.word(pc)
            val width = dexItemWidth(pc, body.size, table.header.version, first, body::word)
            if (width == 0) return null
            when (val op = first and 255) {
                0x28 -> if (!mark((first ushr 8).toByte().toInt())) return null
                0x29, in 0x32..0x3d -> if (!mark(body.word(pc + 1).toShort().toInt())) return null
                0x2a -> if (!mark(intAt(pc + 1))) return null
                0x2b, 0x2c -> {
                    val payload = pc + intAt(pc + 1)
                    val header = if (op == 0x2b) 0x0100 else 0x0200
                    if (payload !in targets.indices || body.word(payload) != header ||
                        dexItemWidth(payload, body.size, table.header.version, header, body::word) == 0) return null
                    val count = body.word(payload + 1)
                    switchBudget -= count
                    if (switchBudget < 0) return null
                    val offsets = payload + (if (op == 0x2b) 4 else 2 + 2 * count)
                    repeat(count) {
                        if (it % 256 == 0) checkpoint()
                        if (!mark(intAt(offsets + 2 * it))) return null
                    }
                }
            }
            pc += width
        }
        return targets
    }

    fun visit(checkpoint: () -> Unit, emit: (ExplicitRoute, Int, Int, Int) -> Unit): Boolean {
        if (!seedParameters()) return false
        val targets = branchTargets(checkpoint) ?: return false
        var pc = 0
        var steps = 0
        while (pc < body.size) {
            if (steps++ % 256 == 0) checkpoint()
            val first = body.word(pc)
            val width = dexItemWidth(pc, body.size, table.header.version, first, body::word)
            if (width == 0) return false
            val op = first and 255
            val aa = first ushr 8
            if (targets[pc]) {
                values.clear()
                result = null
            }
            val previous = result
            result = null
            when (op) {
                0x00 -> if (first != 0) values.clear()
                0x07 -> assign(aa and 15, values[aa ushr 4])
                0x08 -> assign(aa, values[body.word(pc + 1)])
                0x09 -> assign(body.word(pc + 1), values[body.word(pc + 2)])
                0x0c -> assign(aa, previous)
                0x12, in 0x52..0x58 -> {
                    assign(aa and 15, null)
                    if (op == 0x53) assign((aa and 15) + 1, null)
                }
                0x0a, in 0x13..0x15, in 0x60..0x66 -> {
                    assign(aa, null)
                    if (op == 0x61) assign(aa + 1, null)
                }
                0x1a, 0x1b, 0x1c -> {
                    val index = body.word(pc + 1).toLong() or (if (op == 0x1b) body.word(pc + 2).toLong() shl 16 else 0L)
                    val name = if (op == 0x1c) table.typeName(index) else table.dexString(index)
                    val literal = if (name != null && (name == pkg || name in endpoints)) RouteLiteral(name, pc, op == 0x1c) else null
                    assign(aa, literal)
                }
                0x1f, 0x2b, 0x2c, in 0x32..0x3d, in 0x59..0x5f, in 0x67..0x6d -> Unit
                0x22 -> assign(aa, when (table.typeDescriptor(body.word(pc + 1).toLong())) {
                    INTENT -> RouteObject(false)
                    COMPONENT -> RouteObject(true)
                    else -> null
                })
                in 0x6e..0x72, in 0x74..0x78 -> {
                    val target = body.word(pc + 1)
                    val action = operations.getOrNull(target) ?: return false
                    if (op >= 0x74 && aa > 16) {
                        values.clear()
                        complete = false
                        pc += width
                        continue
                    }
                    val args = arguments(pc, first) ?: return false
                    if (action == NavigationOp.OTHER) {
                        for (reg in args) (values[reg] as? RouteObject)?.route = null
                    } else if (op == 0x71 || op == 0x77 || args.isEmpty()) return false
                    else if (action.delivery != null) {
                        if (args.size != action.words || op == 0x70 || op == 0x76) return false
                        val intent = values[args[1]] as? RouteObject
                        val route = intent?.takeUnless { it.isComponent }?.route
                        if (route != null && (route.endpoint.type == action.delivery ||
                                action.delivery == "activity" && route.endpoint.type == "activity-alias")) {
                            emit(route, pc, args[1], target)
                        } else complete = false
                    } else configure(action, args, pc, op == 0x70 || op == 0x76)
                }
                else -> values.clear()
            }
            pc += width
        }
        return complete
    }

    private fun arguments(pc: Int, first: Int): IntArray? {
        val packed = body.word(pc + 2)
        if ((first and 255) >= 0x74) {
            val count = first ushr 8
            if (packed + count > body.registers) return null
            return IntArray(count) { packed + it }
        }
        val count = first ushr 12
        if (count > 5) return null
        return IntArray(count) { i ->
            (if (i == 4) first ushr 8 else packed ushr (4 * i)) and 15
        }.takeIf { registers -> registers.all { it < body.registers } }
    }

    private fun configure(op: NavigationOp, args: IntArray, pc: Int, direct: Boolean) {
        val component = op == NavigationOp.COMPONENT_CLASS || op == NavigationOp.COMPONENT_NAME || op == NavigationOp.COMPONENT_PAIR
        val construct = component || op == NavigationOp.CONSTRUCT || op == NavigationOp.CONSTRUCT_URI
        if (construct != direct) {
            values.clear()
            complete = false
            return
        }
        val receiver = values[args[0]] as? RouteObject
        if (receiver == null || receiver.isComponent != component) {
            if (op != NavigationOp.FLUENT) complete = false
            return
        }
        if (!construct) result = receiver
        if (op == NavigationOp.FLUENT) return
        receiver.route = null
        val expected = when (op) {
            NavigationOp.SET_COMPONENT -> 2
            NavigationOp.CONSTRUCT_URI -> 5
            else -> 3
        }
        if (args.size != expected) {
            complete = false
            return
        }
        if (op == NavigationOp.SET_COMPONENT) {
            val source = values[args[1]] as? RouteObject
            val route = source?.takeIf { it.isComponent }?.route ?: return
            receiver.route = route.copy(setter = pc, component = route.setter)
            return
        }
        if (op == NavigationOp.SET_PAIR || op == NavigationOp.COMPONENT_PAIR) {
            val packageLiteral = values[args[1]] as? RouteLiteral ?: return
            if (packageLiteral.isClass || packageLiteral.name != pkg) return
        }
        val literal = values[args.last()] as? RouteLiteral ?: return
        val expectsClass = op == NavigationOp.CONSTRUCT || op == NavigationOp.CONSTRUCT_URI ||
            op == NavigationOp.SET_CLASS || op == NavigationOp.COMPONENT_CLASS
        if (literal.isClass != expectsClass) return
        val endpoint = endpoints[literal.name] ?: return
        receiver.route = ExplicitRoute(endpoint, literal.address, pc)
    }
}
