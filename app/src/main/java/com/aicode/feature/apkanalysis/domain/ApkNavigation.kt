package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import java.io.IOException
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

private const val NAV_ANDROID = "http://schemas.android.com/apk/res/android"
private const val NAV_AUTO = "http://schemas.android.com/apk/res-auto"
private const val NAV_PREFIX = "http://schemas.android.com/apk/res/"
private const val NAV_STRING = "Ljava/lang/String;"
private const val NAV_BUNDLE = "Landroid/os/Bundle;"
private const val NAV_OPTIONS = "Landroidx/navigation/NavOptions;"
private const val NAV_EXTRAS = "Landroidx/navigation/Navigator\$Extras;"
private const val NAV_FUNCTION = "Lkotlin/jvm/functions/Function1;"
private const val NAV_BUILDER = "Landroidx/navigation/NavGraphBuilder;"
private const val MAX_NAV_ITEMS = 8192
private val navDestinations = setOf("navigation", "fragment", "activity", "dialog")
private val navActions = setOf("navigate", "popBackStack", "setGraph")
private val navResourcePath = Regex("res/(?:[a-zA-Z0-9_-]+/)?[a-zA-Z0-9_-]+\\.xml")
private val routeArgument = Regex("\\{[a-zA-Z_][a-zA-Z_0-9]*\\}")

private data class NavOperation(val role: String, val slot: Int, val text: Boolean)

private fun MethodKey.navOperations(static: Boolean): List<NavOperation>? {
    val default = name.endsWith("\$default")
    val api = name.removeSuffix("\$default")
    val args = descriptor.uiParameters().toMutableList()
    val result = descriptor.substringAfter(')')
    if (default) {
        if (!static || args.size < 2 || args.removeAt(args.lastIndex) != "Ljava/lang/Object;" || args.removeAt(args.lastIndex) != "I") return null
    }
    fun operation(role: String, slot: Int = 1) = listOf(NavOperation(role, slot, args[slot] == NAV_STRING))
    when (owner) {
        "androidx.navigation.NavController", "androidx.navigation.NavHostController", "androidx.navigation.NavGraph" -> {
            if (static != default || default && args.removeFirstOrNull() != owner.dexDescriptor()) return null
            if (api == "popBackStack" && args.isEmpty()) return null
            if (args.firstOrNull() != "I" && args.firstOrNull() != NAV_STRING) {
                return if (api in navActions || api == "setStartDestination") emptyList() else null
            }
            val route = args[0] == NAV_STRING
            val tail = args.drop(1).joinToString("")
            if (owner == "androidx.navigation.NavGraph") {
                return if (api == "setStartDestination" && result == "V" && tail.isEmpty()) listOf(NavOperation("start", 1, route)) else null
            }
            val role = when (api) {
                "setGraph" -> if (result == "V" && !route && (tail.isEmpty() || tail == NAV_BUNDLE)) "graph" else return null
                "popBackStack" -> if (result == "Z" && (tail == "Z" || tail == "ZZ")) "pop" else return null
                "navigate" -> {
                    if (result != "V") return null
                    val suffixes = if (route) setOf("", NAV_FUNCTION, NAV_OPTIONS, NAV_OPTIONS + NAV_EXTRAS)
                        else setOf("", NAV_BUNDLE, NAV_BUNDLE + NAV_OPTIONS, NAV_BUNDLE + NAV_OPTIONS + NAV_EXTRAS)
                    if (tail !in suffixes) return null
                    "navigate"
                }
                else -> return null
            }
            return listOf(NavOperation(role, 1, route))
        }
        "androidx.navigation.compose.NavGraphBuilderKt", "androidx.navigation.NavGraphBuilderKt" -> {
            if (!static || args.firstOrNull() != NAV_BUILDER || result != "V" || args.size < 3) return null
            if (api == "navigation" && args.size >= 4 && args.last() == NAV_FUNCTION) {
                if (args[1] != args[2] || args[1] != NAV_STRING && args[1] != "I") return emptyList()
                return if (args[1] == "I") operation("declaration") + operation("start", 2)
                    else operation("start") + operation("declaration", 2)
            }
            if (owner != "androidx.navigation.compose.NavGraphBuilderKt" || api != "composable" && api != "dialog") return null
            if (args[1] != NAV_STRING) return emptyList()
            if (args.size < 5 || args[2] != "Ljava/util/List;" || args[3] != "Ljava/util/List;") return null
            if (args.last() != "Lkotlin/jvm/functions/Function3;" && args.last() != "Lkotlin/jvm/functions/Function4;") return null
            return operation("declaration")
        }
        "androidx.navigation.compose.NavHostKt" -> {
            if (!static || api != "NavHost" || result != "V" || args.size < 5 ||
                args[0] != "Landroidx/navigation/NavHostController;" || NAV_FUNCTION !in args ||
                "Landroidx/compose/runtime/Composer;" !in args) return null
            if (args[1] != NAV_STRING) return emptyList()
            return operation("start")
        }
    }
    return null
}

private class NavRoute(val id: Int, val raw: String) {
    private val path = raw.substringBefore('?')
    val segments = path.split('/')
    val parameters = segments.count { routeArgument.matches(it) }
    fun matches(query: String) = path.contains(query, true)
    fun accepts(value: NavRoute): Boolean = parameters > 0 && value.parameters == 0 && '?' !in raw && '?' !in value.raw &&
        segments.size == value.segments.size && segments.indices.all { i ->
            segments[i] == value.segments[i] || value.segments[i].isNotEmpty() && routeArgument.matches(segments[i])
        }
}

private class NavXml(
    val entry: String, val index: Int, val kind: String, val tag: String, val id: Int?, val parent: NavXml?,
    val target: Int?, val pop: Int?, val className: String?, val route: NavRoute?, val graphId: Int?,
)

private class NavCall(
    val dex: String, val caller: MethodKey, val site: UiSite, val op: NavOperation, val register: Int,
    val origin: Int, val evidence: String, val id: Int?, val route: NavRoute?,
)

private class NavigationLinks(private val study: ApkStudy) {
    private val page = study.page
    private val query = study.request.query
    private val checkpoint = study.checkpoint
    private val archive = study.archive
    private val pkg = archive.binaryManifest?.elements?.firstOrNull()?.attributes?.singleOrNull {
        it.namespace == null && it.name == "package" && it.referenceId == null
    }?.value?.takeIf { it.uiClassName() }
    private val names = hashMapOf<Int, String>()
    private val resourceFields = hashMapOf<String, Int>()
    private val layouts = linkedMapOf<String, Int>()
    private val xmlNodes = mutableListOf<NavXml>()
    private val ids = hashMapOf<Int, MutableList<NavXml>>()
    private val graphs = hashMapOf<Int, MutableList<NavXml>>()
    private val routes = linkedMapOf<String, NavRoute>()
    private val declarations = linkedMapOf<NavRoute, MutableList<NavXml>>()
    private val code = mutableListOf<NavCall>()
    private val codeDeclarations = linkedMapOf<NavRoute, MutableList<NavCall>>()
    private val codeIds = hashMapOf<Int, MutableList<NavCall>>()
    private val budget = UiFlowBudget()
    private var comparisons = 250_000
    private var text = 4_000_000

    private fun registerRoute(raw: String, entry: String): NavRoute? {
        if (raw.length !in 1..256 || raw.any { !it.isLetterOrDigit() && it !in "_./{}-?=&" } || raw.startsWith('?')) {
            page.skip(entry, "unsupported_route_literal")
            return null
        }
        if (routes.size >= MAX_NAV_ITEMS && raw !in routes) { page.skip(entry, "route_limit"); return null }
        return routes.getOrPut(raw) { NavRoute(routes.size + 1, raw) }
    }

    private fun resources() {
        val table = archive.resourceTable
        if (table == null) {
            if (archive.files.any { it.path == "resources.arsc" }) page.skip("resources.arsc", "unreadable_table")
            return
        }
        for ((i, item) in table.resources.withIndex()) {
            if (i % 128 == 0) checkpoint()
            val type = item.name.substringAfter(':').substringBefore('/')
            if (type != "id" && type != "navigation") continue
            val name = item.name.substringAfter('/')
            val owner = item.name.substringBefore(':')
            if (!name.uiIdentifier() || !owner.uiClassName()) { page.skip("resources.arsc", "unsupported_resource_name"); continue }
            if (names.size >= 32_768) { page.skip("resources.arsc", "navigation_resource_limit"); break }
            val id = item.id.toInt()
            names[id] = item.name
            val field = "$owner.R\$$type.$name"
            if (resourceFields.put(field, id) != null) resourceFields[field] = 0
            if (type != "navigation") continue
            for (value in table.values[item.id].orEmpty()) {
                checkpoint()
                if (value.type != 3 || value.attribute != null || !navResourcePath.matches(value.value)) {
                    page.skip("resources.arsc", "unsupported_navigation_value")
                    continue
                }
                val previous = layouts.put(value.value, id)
                if (previous != null && previous != id) {
                    layouts[value.value] = 0
                    page.skip("resources.arsc", "ambiguous_graph_file")
                }
            }
        }
    }

    fun xml() {
        resources()
        var remaining = 16L * 1024 * 1024
        var files = 0
        ZipFile(study.file).use { zip ->
            for (path in layouts.keys) {
                checkpoint()
                if (zip.getEntry(path) == null) page.skip(path, "missing_navigation_xml")
            }
            for (file in archive.files) {
                checkpoint()
                val path = file.path
                if (path !in layouts && !((path.startsWith("res/navigation/") || path.startsWith("res/navigation-")) &&
                        path.endsWith(".xml"))) continue
                if (!navResourcePath.matches(path)) { page.skip("res/navigation", "unsupported_navigation_path"); continue }
                if (file.bytes > XML_ENTRY_LIMIT) { page.skip(path, "xml_entry_limit"); continue }
                if (++files > 512 || file.bytes > remaining || xmlNodes.size >= MAX_NAV_ITEMS) {
                    page.skip(path, "navigation_xml_limit")
                    break
                }
                remaining -= file.bytes
                val document = try { parseBinaryXml(zip.readApkEntry(path, XML_ENTRY_LIMIT, checkpoint), checkpoint) }
                    catch (_: IOException) { null }
                val root = document?.elements?.firstOrNull()
                if (document == null || root == null || root.name != "navigation" || root.namespace != null) {
                    page.skip(path, "unreadable_navigation_xml")
                    continue
                }
                parse(path, document.elements)
            }
        }
        for (node in xmlNodes) {
            checkpoint()
            val targets = node.target?.let { if (node.tag == "include") graphs[it] else ids[it] }.orEmpty()
            val target = targets.singleOrNull()
            if (node.target != null && target == null) {
                if (targets.isEmpty()) page.skip(node.entry, "unresolved_navigation_target") else page.ambiguous = true
            }
            if (study.request.section == "code") continue
            if (!node.matches() && target?.matches() != true && node.parent?.matches() != true) continue
            page.add {
                put("kind", node.kind)
                put("evidence", "binary_navigation_xml")
                put("element", node.tag)
                put("entry", node.entry)
                put("index", node.index)
                resource("resource", node.id)
                resource("graph", node.graphId)
                if (node.parent != null) {
                    put("parentIndex", node.parent.index)
                    resource("source", node.parent.id)
                }
                if (node.className != null) put("className", node.className)
                if (node.route != null) routeFields(node.route)
                if (node.target != null) {
                    resource(when (node.tag) { "navigation" -> "startDestination"; "include" -> "includedGraph"; else -> "destination" }, node.target)
                    put("targetCount", targets.size)
                    if (target != null) targetInfo(target)
                }
                resource("popUpTo", node.pop)
            }
        }
    }

    private fun parse(path: String, elements: List<ApkManifestElement>) {
        val stack = arrayOfNulls<NavXml>(128)
        for ((i, node) in elements.withIndex()) {
            if (i % 64 == 0) checkpoint()
            if (xmlNodes.size >= MAX_NAV_ITEMS) { page.skip(path, "navigation_node_limit"); return }
            stack[node.depth] = null
            val parent = stack.getOrNull(node.depth - 1)
            if (node.depth > 0 && parent == null) continue
            if (node.namespace != null) { page.skip(path, "unsupported_navigation_namespace"); continue }
            val kind = when (node.name) {
                "navigation" -> "navigation_graph"
                "fragment", "activity", "dialog" -> "destination"
                "deepLink" -> "deep_link"
                "action", "include", "argument" -> node.name
                else -> { page.skip(path, "unsupported_navigator"); continue }
            }
            if (parent != null && when (node.name) {
                "argument" -> parent.tag !in navDestinations && parent.tag != "action"
                "action", "deepLink" -> parent.tag !in navDestinations
                else -> parent.tag != "navigation"
            }) { page.skip(path, "invalid_navigation_parent"); continue }
            fun attr(name: String, android: Boolean = false) = node.attributes.singleOrNull {
                it.name == name && if (android) it.namespace == NAV_ANDROID else
                    it.namespace == NAV_AUTO || pkg != null && it.namespace == NAV_PREFIX + pkg
            }
            val id = attr("id", true)?.referenceId
            val className = if (kind == "destination") attr("name", true)?.takeIf { it.referenceId == null }?.value?.let {
                if (it.startsWith('.') && pkg != null) pkg + it else it
            }?.takeIf { it.uiClassName() } else null
            val route = if (node.name in navDestinations) attr("route")?.let {
                if (it.referenceId != null) { page.skip(path, "unresolved_route_reference"); null } else registerRoute(it.value, path)
            } else null
            val target = when (node.name) {
                "navigation" -> attr("startDestination")?.referenceId
                "action" -> attr("destination")?.referenceId
                "include" -> attr("graph")?.referenceId
                else -> null
            }
            val pop = if (node.name == "action") attr("popUpTo")?.referenceId else null
            if (node.name == "action" && (id == null || target == null && pop == null) || node.name == "include" && target == null ||
                kind == "destination" && className == null || node.name == "navigation" && target == null && attr("startDestination") != null) {
                page.skip(path, "unresolved_navigation_attribute")
            }
            val graph = if (i == 0) layouts[path]?.takeIf { it != 0 } else null
            val destination = NavXml(path, i, kind, node.name, id, parent, target, pop, className, route, graph)
            stack[node.depth] = destination
            xmlNodes.add(destination)
            if (id != null && (node.name in navDestinations || node.name == "action")) ids.getOrPut(id) { mutableListOf() }.add(destination)
            if (graph != null) graphs.getOrPut(graph) { mutableListOf() }.add(destination)
            if (route != null) declarations.getOrPut(route) { mutableListOf() }.add(destination)
        }
    }

    fun calls() {
        for (part in study.parts) {
            checkpoint()
            if (!part.callsComplete) page.skip(part.dex, "partial_invokes")
            page.dynamicCalls += part.dynamicCalls
            val tested = BooleanArray(part.count * 2)
            val known = arrayOfNulls<MethodKey>(tested.size)
            val calls = linkedMapOf<Int, MutableList<UiSite>>()
            part.sites(strings = false) { caller, pc, opcode, id, _ ->
                if (opcode != 0x71 && opcode != 0x77 && opcode != 0x6e && opcode != 0x74 || budget.sites < 0) return@sites
                val static = opcode == 0x71 || opcode == 0x77
                val index = id + if (static) part.count else 0
                if (!tested[index]) {
                    tested[index] = true
                    val key = part.method(id)
                    if (!key.owner.startsWith("androidx.navigation.")) return@sites
                    val operations = key.navOperations(static) ?: return@sites
                    if (operations.isEmpty()) { page.skip(part.dex, "unsupported_navigation_overload"); return@sites }
                    if (key.uiSymbol()) known[index] = key
                }
                val key = known[index] ?: return@sites
                if (--budget.sites < 0) { page.skip(part.dex, "navigation_site_limit"); return@sites }
                calls.getOrPut(caller) { mutableListOf() }.add(UiSite(caller, pc, opcode, key))
            }
            study.uiArguments(part, calls, budget) { site, flow ->
                val caller = part.method(site.caller)
                if (!caller.uiSymbol()) { page.skip(part.dex, "unsupported_navigation_symbol"); return@uiArguments }
                for (op in site.target.navOperations(site.static).orEmpty()) record(part.dex, caller, site, op, flow)
            }
            if (budget.units < 0 || budget.methods < 0 || budget.sites < 0 || text < 0) break
        }
        val templates = (declarations.keys + codeDeclarations.keys).filter { it.parameters > 0 }
        val resolved = hashMapOf<NavRoute, NavRoute?>()
        for (call in code) {
            checkpoint()
            val id = call.id
            val route = call.route
            val linked = when {
                route == null -> null
                route in declarations || route in codeDeclarations -> route
                route in resolved -> resolved[route]
                else -> matchTemplate(templates, route).also { resolved[route] = it }
            }
            val matches = when {
                id != null -> if (call.op.role == "graph") graphs[id] else ids[id]
                linked != null -> declarations[linked]
                else -> null
            }.orEmpty()
            val target = matches.singleOrNull()
            val end = target?.target?.let { ids[it]?.singleOrNull() }
            val definitions = (if (id != null) codeIds[id] else linked?.let { codeDeclarations[it] }).orEmpty()
            val definition = definitions.singleOrNull()?.takeUnless { it === call }
            if (matches.size + definitions.size > 1) page.ambiguous = true
            if (!call.caller.owner.contains(query, true) && !call.caller.name.contains(query, true) && !call.site.target.name.contains(query, true) &&
                !matchesId(id) && route?.matches(query) != true && linked?.matches(query) != true && target?.matches() != true && end?.matches() != true) continue
            page.add {
                put("kind", if (call.op.role == "declaration") "route_declaration" else "navigation_call")
                put("operation", call.op.role)
                put("dex", call.dex)
                put("methodIndex", call.site.caller)
                methodFields(call.caller)
                put("address", call.site.address)
                put("opcode", dexOpcode(call.site.opcode, "040")?.mnemonic)
                put("calleeClass", call.site.target.owner)
                put("calleeName", call.site.target.name)
                put("calleeDescriptor", call.site.target.descriptor)
                put("argumentRegister", call.register)
                put("originAddress", call.origin)
                put("evidence", call.evidence)
                resource("resource", id)
                if (route != null) routeFields(route)
                put("xmlCandidates", matches.size)
                put("codeDeclarations", definitions.size)
                if (linked != null) {
                    put("matchedRouteId", linked.id)
                    put("match", if (linked === route) "exact_route" else "path_template_candidate")
                } else if (id != null && matches.isNotEmpty()) put("match", "resource_id")
                if (target != null) {
                    targetInfo(target)
                    resource("destination", target.target)
                    if (end?.className != null) put("destinationClass", end.className)
                }
                if (definition != null) {
                    put("declarationDex", definition.dex)
                    put("declarationMethodIndex", definition.site.caller)
                    put("declarationAddress", definition.site.address)
                }
            }
        }
    }

    private fun matchTemplate(templates: List<NavRoute>, route: NavRoute): NavRoute? {
        var found: NavRoute? = null
        for (candidate in templates) {
            if (--comparisons < 0) { page.budgetReached = true; return null }
            if (comparisons % 128 == 0) checkpoint()
            if (!candidate.accepts(route)) continue
            if (found != null) { page.ambiguous = true; return null }
            found = candidate
        }
        return found
    }

    private fun record(dex: String, caller: MethodKey, site: UiSite, op: NavOperation, flow: UiArguments) {
        if (code.size >= MAX_NAV_ITEMS || text < 0) { page.skip(dex, "navigation_call_limit"); return }
        val source = flow.origin(site.address, op.slot)
        if (source == null) { page.skip(dex, "unresolved_navigation_argument"); return }
        val instruction = source.instruction
        var id: Int? = null
        var route: NavRoute? = null
        val evidence = when {
            op.text && (instruction.opcode == Opcode.CONST_STRING || instruction.opcode == Opcode.CONST_STRING_JUMBO) -> {
                val raw = (source.reference as StringReference).string
                text -= raw.length
                route = registerRoute(raw, dex) ?: return
                "unique_const_string_argument"
            }
            !op.text && (instruction.opcode == Opcode.CONST || instruction.opcode == Opcode.CONST_HIGH16) -> {
                val value = (instruction as NarrowLiteralInstruction).narrowLiteral
                if (value !in names && value !in ids && value !in graphs) {
                    page.skip(dex, "unknown_navigation_resource")
                    return
                }
                id = value
                "unique_resource_constant_argument"
            }
            !op.text && instruction.opcode == Opcode.SGET -> {
                val field = source.reference as FieldReference
                val owner = methodDescriptorToName(field.definingClass)
                id = resourceFields["$owner.${field.name}"]?.takeIf { it != 0 && field.type == "I" }
                if (id == null) { page.skip(dex, "unresolved_navigation_field"); return }
                "unique_resource_field_argument"
            }
            else -> { page.skip(dex, "dynamic_navigation_argument"); return }
        }
        text -= caller.owner.length + caller.descriptor.length + caller.name.length + site.target.descriptor.length
        if (text < 0) { page.skip(dex, "navigation_text_limit"); return }
        val call = NavCall(dex, caller, site, op, source.register, source.address, evidence, id, route)
        code.add(call)
        if (op.role == "declaration") {
            if (id != null) codeIds.getOrPut(id) { mutableListOf() }.add(call)
            if (route != null) codeDeclarations.getOrPut(route) { mutableListOf() }.add(call)
        }
    }

    private fun matchesId(id: Int?) = id != null && (id.resourceHex().contains(query, true) || names[id]?.contains(query, true) == true)
    private fun NavXml.matches() = entry.contains(query, true) || className?.contains(query, true) == true || matchesId(id) ||
        matchesId(target) || matchesId(graphId) || matchesId(pop) || route?.matches(query) == true

    private fun JsonObjectBuilder.resource(prefix: String, id: Int?) {
        if (id == null) return
        put("${prefix}Id", id.resourceHex())
        if (id in names) put("${prefix}Name", names[id])
    }

    private fun JsonObjectBuilder.routeFields(route: NavRoute) {
        put("routeId", route.id)
        put("pathParameters", route.parameters)
        put("routeRedacted", true)
    }

    private fun JsonObjectBuilder.targetInfo(target: NavXml) {
        put("targetEntry", target.entry)
        put("targetIndex", target.index)
        put("targetKind", target.kind)
        if (target.className != null) put("targetClassName", target.className)
    }
}

internal fun ApkStudy.navigation() {
    checkpoint()
    val links = NavigationLinks(this)
    links.xml()
    if (request.section != "xml") links.calls()
}
