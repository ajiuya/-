package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ApkStudy.architecture() {
    for (name in archive.frameworks) if (name.contains(request.query, true)) page.add {
        put("kind", "framework")
        put("framework", name)
        put("evidence", "packaging_hint")
    }
    groupedDependencies()
}

private fun framework(name: String): String? = when {
    name.startsWith("androidx.compose.") -> "Jetpack Compose"
    name.startsWith("androidx.lifecycle.ViewModel") -> "AndroidX ViewModel"
    name.startsWith("androidx.lifecycle.") -> "AndroidX Lifecycle"
    name.startsWith("androidx.room.") -> "Room"
    name.startsWith("androidx.navigation.") -> "Jetpack Navigation"
    name.startsWith("androidx.work.") -> "WorkManager"
    name.startsWith("androidx.fragment.") -> "AndroidX Fragment"
    name.startsWith("androidx.appcompat.") -> "AppCompat"
    name.startsWith("androidx.databinding.") -> "Data Binding"
    name.startsWith("dagger.hilt.") -> "Hilt"
    name.startsWith("dagger.") -> "Dagger"
    name.startsWith("org.koin.") -> "Koin"
    name.startsWith("retrofit2.") -> "Retrofit"
    name.startsWith("okhttp3.") -> "OkHttp"
    name.startsWith("io.reactivex.") -> "RxJava"
    name.startsWith("kotlinx.coroutines.") -> "Kotlin Coroutines"
    else -> null
}

private fun layer(name: String): String? {
    val simple = name.substringAfterLast('.').substringBefore('$')
    return when {
        simple.endsWith("ViewModel") || simple == "ViewModelProvider" -> "viewmodel"
        simple.endsWith("Presenter") -> "presenter"
        simple.endsWith("Controller") -> "controller"
        simple.endsWith("Activity") || simple.endsWith("Fragment") || simple.endsWith("View") ||
            simple.endsWith("Screen") || name.startsWith("androidx.compose.") -> "ui"
        simple.endsWith("UseCase") || simple.endsWith("Interactor") -> "domain"
        simple.endsWith("Repository") || simple.endsWith("RepositoryImpl") -> "repository"
        simple.endsWith("Dao") || simple.endsWith("Database") || name.startsWith("androidx.room.") -> "storage"
        simple.endsWith("Api") || name.startsWith("retrofit2.") || name.startsWith("okhttp3.") -> "network"
        name.startsWith("dagger.") || name.startsWith("org.koin.") -> "di"
        else -> null
    }
}

private fun packageLayer(owner: String) = when {
    ".viewmodel." in owner -> "viewmodel"
    ".ui." in owner || ".view." in owner || ".presentation." in owner -> "ui"
    ".domain." in owner || ".usecase." in owner -> "domain"
    ".repository." in owner -> "repository"
    ".network." in owner || ".remote." in owner -> "network"
    ".database." in owner || ".local." in owner -> "storage"
    ".data." in owner -> "data"
    ".di." in owner -> "di"
    else -> "unclassified"
}

private class GroupSample(val owner: String, val dex: String, val evidence: String, val parent: String) {
    var count = 0
    var buildConfig: String? = null
}

private data class GroupEdge(val from: String, val to: String, val relation: String)

private class DependencySample(
    val part: DexAnalysisIndex, val owner: String, val target: String, val relation: String,
    val caller: Int, val address: Int, val opcode: Int, val callee: Int,
) {
    var count = 1
    fun json() = buildJsonObject {
        put("dex", part.dex)
        put("className", owner)
        put("targetClassName", target)
        put("relation", relation)
        if (caller >= 0) {
            put("methodIndex", caller)
            put("memberName", part.method(caller).name)
            put("address", address)
            put("opcode", dexOpcode(opcode, "040")?.mnemonic)
            put("declaredMethodIndex", callee)
            put("targetMemberName", part.method(callee).name)
        }
    }
}

private fun GroupEdge.pattern(): String? = when {
    from == "ui" && to == "viewmodel" -> "MVVM"
    from == "ui" && to == "presenter" || from == "presenter" && to == "ui" -> "MVP"
    from == "ui" && to == "controller" -> "MVC"
    else -> null
}

internal fun ApkStudy.groupedDependencies(
    metadata: Map<String, String> = emptyMap(), module: ((String) -> String)? = null,
) {
    val query = request.query
    val definitions = hashMapOf<String, String>()
    val nodes = linkedMapOf<String, GroupSample>()
    val edges = linkedMapOf<GroupEdge, DependencySample>()
    val frameworks = linkedMapOf<String, DependencySample>()
    var definitionChars = 4_000_000
    var remainingText = 32_000_000
    var remainingSites = 1_200_000
    for (part in parts) {
        checkpoint()
        if (!part.classesComplete) page.skip(part.dex, "partial_classes")
        if (!part.callsComplete) page.skip(part.dex, "partial_calls")
        page.dynamicCalls += part.dynamicCalls
        if (definitionChars < 0) continue
        part.relations { owner, parent, iface ->
            if (iface || definitionChars < 0) return@relations
            definitionChars -= owner.length + parent.length
            if (definitionChars < 0 || definitions.size >= 100_000) {
                definitionChars = -1
                return@relations page.skip(part.dex, "structure_definition_limit")
            }
            val inherited = if (module == null) layer(parent) else null
            val named = if (module == null && inherited == null) layer(owner) else null
            val group = module?.invoke(owner) ?: inherited ?: named ?: packageLayer(owner)
            if (definitions.putIfAbsent(owner, group) != null) {
                page.ambiguous = true
                return@relations
            }
            if (module == null) framework(owner)?.let { name ->
                if (name !in frameworks && (name.contains(query, true) || owner.contains(query, true))) {
                    frameworks[name] = DependencySample(part, owner, owner, "defined_class", -1, -1, -1, -1)
                }
            }
            if (!group.contains(query, true) && !owner.contains(query, true) && !parent.contains(query, true) &&
                metadata[group]?.contains(query, true) != true) return@relations
            if (nodes.size >= 4096 && group !in nodes) return@relations page.skip(part.dex, "group_limit")
            val node = nodes.getOrPut(group) {
                val reason = when {
                    module != null -> "package_prefix"
                    inherited != null -> "superclass"
                    named != null -> "class_name"
                    else -> "package_name"
                }
                GroupSample(owner, part.dex, reason, parent)
            }
            node.count++
            if (owner.endsWith(".BuildConfig")) node.buildConfig = owner
        }
    }
    fun observe(
        part: DexAnalysisIndex, owner: String, target: String, relation: String,
        caller: Int = -1, address: Int = -1, opcode: Int = -1, callee: Int = -1,
    ) {
        if (remainingSites-- <= 0) return
        val from = definitions[owner] ?: return
        if (target.isEmpty() || target == "java.lang.Object") return
        fun sample() = DependencySample(part, owner, target, relation, caller, address, opcode, callee)
        if (module == null) framework(target)?.let { name ->
            if ((frameworks[name]?.relation ?: "defined_class") == "defined_class" &&
                (name.contains(query, true) || owner.contains(query, true) || target.contains(query, true))) {
                frameworks[name] = sample()
            }
        }
        val to = definitions[target] ?: if (module != null) {
            if (target.startsWith("android.") || target.startsWith("java.")) return
            module(target)
        } else layer(target) ?: return
        if (from == to) return
        val edge = GroupEdge(from, to, relation)
        if (query.isNotEmpty() && !from.contains(query, true) && !to.contains(query, true) &&
            !owner.contains(query, true) && !target.contains(query, true) &&
            metadata[from]?.contains(query, true) != true && metadata[to]?.contains(query, true) != true &&
            (module != null || edge.pattern()?.contains(query, true) != true)) return
        val existing = edges[edge]
        if (existing != null) existing.count++
        else if (edges.size < 4096) edges[edge] = sample()
        else page.skip(part.dex, "structure_edge_limit")
    }
    for (part in parts) {
        checkpoint()
        part.relations { owner, parent, iface ->
            observe(part, owner, parent, if (iface) "interface" else "superclass")
        }
        val owners = arrayOfNulls<String>(part.count)
        fun owner(id: Int) = owners[id] ?: part.method(id).let { method ->
            remainingText -= method.owner.length + method.name.length + method.descriptor.length
            method.owner.also { owners[id] = it }
        }
        part.sites(strings = false) { caller, address, opcode, target, _ ->
            if (remainingSites < 0 || remainingText < 0) return@sites
            observe(part, owner(caller), owner(target), "invoke", caller, address, opcode, target)
        }
        if (remainingSites < 0 || remainingText < 0) {
            page.skip(part.dex, "structure_scan_limit")
            break
        }
    }
    for ((name, sample) in frameworks) page.add {
        put("kind", "framework")
        put("framework", name)
        put("evidence", sample.relation)
        put("sample", sample.json())
    }
    for ((group, node) in nodes.entries.sortedByDescending { it.value.count }) {
        checkpoint()
        page.add {
            put("kind", if (module == null) "layer" else "module")
            put(if (module == null) "layer" else "module", group)
            put("matchingClasses", node.count)
            put("className", node.owner)
            put("dex", node.dex)
            put("evidence", node.evidence)
            if (node.evidence == "superclass") put("superclass", node.parent)
            if (module != null && node.buildConfig != null) put("buildConfig", node.buildConfig)
            metadata[group]?.let { put("matchingMetadataPath", it) }
        }
    }
    for ((edge, sample) in edges.entries.sortedByDescending { it.value.count }) {
        checkpoint()
        page.add {
            put("kind", "dependency")
            put(if (module == null) "fromLayer" else "fromModule", edge.from)
            put(if (module == null) "toLayer" else "toModule", edge.to)
            if (module == null) edge.pattern()?.let { put("patternCandidate", it) }
            put("relation", edge.relation)
            put("count", sample.count)
            put("sample", sample.json())
            put("sampleTargetDefined", sample.target in definitions)
        }
    }
}
