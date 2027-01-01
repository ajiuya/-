package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_GRAPH_NODES = 1024
private const val MAX_GRAPH_EDGES = 4096

private fun ApkQuery.accepts(owner: String) = packagePrefix == null || owner.startsWith("$packagePrefix.")

private data class CallEdge(
    val from: MethodKey, val to: MethodKey, val dex: String, val index: Int, val address: Int, val opcode: Int,
)

private fun JsonObjectBuilder.edge(edge: CallEdge, level: Int) {
    put("depth", level)
    put("dex", edge.dex)
    put("methodIndex", edge.index)
    put("address", edge.address)
    put("opcode", dexOpcode(edge.opcode, "040")?.mnemonic)
    put("caller", buildJsonObject { methodFields(edge.from) })
    put("callee", buildJsonObject { methodFields(edge.to) })
}

internal fun AnalysisPage.callGraph(parts: List<DexAnalysisIndex>) {
    val root = requireNotNull(request.className)
    val reverse = request.section == "callers"
    val destination = request.destination
    val predecessors = hashMapOf<MethodKey, CallEdge>()
    val visited = hashSetOf<MethodKey>()
    var frontier = emptySet<MethodKey>()
    var edges = 0
    var stopped = false
    for (part in parts) {
        dynamicCalls += part.dynamicCalls
        if (!part.callsComplete) skip(part.dex, "partial_calls")
    }
    for (level in 1..request.depth) {
        val next = linkedSetOf<MethodKey>()
        val defined = hashSetOf<MethodKey>()
        val hashes = if (level == 1) setOf(root.hashCode()) else frontier.mapTo(hashSetOf()) { it.owner.hashCode() }
        for (part in parts) {
            val ids = BooleanArray(part.count)
            var found = false
            part.methods(hashes) { id, method, flags ->
                // The hash only narrows candidates. Cross-DEX identities include the full prototype.
                val match = if (level == 1) method.owner == root && method.name == request.memberName &&
                    (request.descriptor == null || request.descriptor == method.descriptor) else method in frontier
                if (match && !stopped) {
                    if (flags != -1 && !defined.add(method)) ambiguous = true
                    visited.add(method)
                    if (visited.size > MAX_GRAPH_NODES) stopped = true
                    ids[id] = true
                    found = true
                }
            }
            if (stopped) break
            if (!found) continue
            part.sites(strings = false) { caller, address, opcode, target, _ ->
                if (stopped || !ids[if (reverse) target else caller]) return@sites
                val other = part.method(if (reverse) caller else target)
                if (!request.accepts(other.owner)) return@sites
                if (++edges > MAX_GRAPH_EDGES || other !in visited && next.add(other) && visited.size + next.size > MAX_GRAPH_NODES) {
                    stopped = true
                    return@sites
                }
                val edge = CallEdge(part.method(caller), part.method(target), part.dex, caller, address, opcode)
                if (destination == null) add { edge(edge, level) }
                else if (other !in visited || other == destination) predecessors.putIfAbsent(other, edge)
            }
            if (stopped) break
        }
        if (stopped) budgetReached = true
        if (destination != null && destination in predecessors) {
            val path = mutableListOf<CallEdge>()
            var end: MethodKey = destination
            do {
                val previous = predecessors.getValue(end)
                path.add(previous)
                end = previous.from
            } while (end.owner != root || end.name != request.memberName || end.descriptor != request.descriptor)
            for ((i, item) in path.asReversed().withIndex()) add { edge(item, i + 1) }
            pathLength = path.size
            return
        }
        if (stopped) break
        next.removeAll(visited)
        if (next.isEmpty()) break
        frontier = next
    }
}

internal fun AnalysisPage.classTree(parts: List<DexAnalysisIndex>) {
    val section = request.section
    val down = section == "children" || section == "implementations"
    var frontier = setOf(requireNotNull(request.className))
    val visited = hashSetOf<String>()
    var edges = 0
    var stopped = false
    for (part in parts) if (!part.classesComplete) skip(part.dex, "partial_classes")
    for (level in 1..request.depth) {
        visited.addAll(frontier)
        val next = linkedSetOf<String>()
        val definitions = hashSetOf<String>()
        for (part in parts) {
            part.relations { owner, parent, iface ->
                if (stopped) return@relations
                if (!iface && owner in frontier && !definitions.add(owner)) ambiguous = true
                if (parent.isEmpty() || (if (down) parent else owner) !in frontier) return@relations
                if (section == "implementations" && level == 1 && !iface) return@relations
                if ((section == "parents" || section == "children") && iface) return@relations
                val other = if (down) owner else parent
                if (!request.accepts(other)) return@relations
                if (other !in visited && next.add(other) && visited.size + next.size > MAX_GRAPH_NODES) {
                    stopped = true
                    return@relations
                }
                if (section == "interfaces" && !iface) return@relations
                if (++edges > MAX_GRAPH_EDGES) {
                    stopped = true
                    return@relations
                }
                add {
                    put("depth", level)
                    put("dex", part.dex)
                    put("className", owner)
                    put("parent", parent)
                    put("relation", if (iface) "interface" else "superclass")
                }
            }
            if (stopped) {
                budgetReached = true
                return
            }
        }
        if (next.isEmpty()) break
        frontier = next
    }
}
