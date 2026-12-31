package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MANIFEST_FILE = "AndroidManifest.xml"
private const val MAX_COMPONENTS = 1024
private const val MAX_CALLBACKS = 4096
private const val MAX_CHAIN_EDGES = 12_000
private const val BUNDLE_TYPE = "Landroid/os/Bundle;"
private const val INTENT_TYPE = "Landroid/content/Intent;"
private const val CONTEXT_TYPE = "Landroid/content/Context;"
private val componentKinds = setOf("activity", "activity-alias", "provider", "service", "receiver")
private val activityKinds = setOf("activity", "activity-alias")
private val foregroundCallbacks = setOf("onCreate($BUNDLE_TYPE)V", "onStart()V", "onResume()V")
private val memoryCallbacks = setOf("onLowMemory()V", "onTrimMemory(I)V", "onConfigurationChanged(Landroid/content/res/Configuration;)V")
private val launchCallbacks = mapOf(
    "application" to setOf("onCreate()V", "attachBaseContext($CONTEXT_TYPE)V"),
    "activity" to foregroundCallbacks + setOf("onCreate(${BUNDLE_TYPE}Landroid/os/PersistableBundle;)V", "attachBaseContext($CONTEXT_TYPE)V"),
    "provider" to setOf("onCreate()Z", "attachInfo(${CONTEXT_TYPE}Landroid/content/pm/ProviderInfo;)V"),
    "initializer" to setOf("create($CONTEXT_TYPE)Ljava/lang/Object;", "dependencies()Ljava/util/List;"),
    "receiver" to setOf("onReceive($CONTEXT_TYPE$INTENT_TYPE)V"),
)
private val lifecycleCallbacks = launchCallbacks + mapOf(
    "application" to launchCallbacks.getValue("application") + memoryCallbacks + "onTerminate()V",
    "activity" to launchCallbacks.getValue("activity") + memoryCallbacks + setOf(
        "onPause()V", "onStop()V", "onDestroy()V", "onRestart()V", "onPostResume()V", "onNewIntent($INTENT_TYPE)V",
        "onSaveInstanceState($BUNDLE_TYPE)V", "onRestoreInstanceState($BUNDLE_TYPE)V", "onPostCreate($BUNDLE_TYPE)V",
        "onActivityResult(II$INTENT_TYPE)V", "onUserLeaveHint()V", "onWindowFocusChanged(Z)V",
    ),
    "provider" to launchCallbacks.getValue("provider") + memoryCallbacks + "shutdown()V",
    "service" to memoryCallbacks + setOf(
        "onCreate()V", "onStart(${INTENT_TYPE}I)V", "onStartCommand(${INTENT_TYPE}II)I", "onDestroy()V",
        "onBind($INTENT_TYPE)Landroid/os/IBinder;", "onUnbind($INTENT_TYPE)Z", "onRebind($INTENT_TYPE)V",
        "onTaskRemoved($INTENT_TYPE)V", "onHandleIntent($INTENT_TYPE)V",
    ),
    "fragment" to foregroundCallbacks + setOf(
        "onAttach($CONTEXT_TYPE)V", "onAttach(Landroid/app/Activity;)V", "onDetach()V", "onPause()V", "onStop()V",
        "onDestroy()V", "onDestroyView()V", "onViewCreated(Landroid/view/View;$BUNDLE_TYPE)V",
        "onCreateView(Landroid/view/LayoutInflater;Landroid/view/ViewGroup;$BUNDLE_TYPE)Landroid/view/View;",
        "onSaveInstanceState($BUNDLE_TYPE)V", "onViewStateRestored($BUNDLE_TYPE)V", "onActivityCreated($BUNDLE_TYPE)V",
    ),
)
private val callbackSignatures = lifecycleCallbacks.values.flatten().toSet() + setOf("<init>()V", "<clinit>()V")
private val fragmentBases = setOf("android.app.Fragment", "androidx.fragment.app.Fragment", "android.support.v4.app.Fragment")

private class ComponentRoot(
    val type: String, val name: String, val owner: String, val index: Int?, val process: String?, val evidence: String,
) {
    val ancestors = mutableListOf<String>()
    val kind get() = if (type == "activity-alias") "activity" else type
    fun matches(query: String) = name.contains(query, true) || type.contains(query, true) || owner.contains(query, true) ||
        evidence.contains(query, true) || ancestors.any { it.contains(query, true) }
}

private fun JsonObjectBuilder.component(root: ComponentRoot) {
    put("componentType", root.type)
    put("componentName", root.name)
    put("entryEvidence", root.evidence)
    root.index?.let { put("manifestIndex", it) }
    root.process?.let { put("process", it) }
    if (root.name != root.owner) put("targetActivity", root.owner)
}

private fun ApkStudy.manifestRoots(startup: Boolean): MutableList<ComponentRoot> {
    val roots = mutableListOf<ComponentRoot>()
    val nodes = archive.binaryManifest?.elements
    val pkg = nodes?.firstOrNull()?.takeIf { it.namespace == null && it.name == "manifest" }?.literal("package", null)
    if (nodes == null || pkg == null) {
        page.skip(MANIFEST_FILE, "unreadable_manifest")
        return roots
    }
    fun qualified(name: String?): String? = when {
        name == null -> null
        name.startsWith('.') -> pkg + name
        '.' !in name -> "$pkg.$name"
        else -> name
    }?.takeIf { it.length <= 512 }
    fun entrySource(i: Int, kind: String): String? {
        if (!startup) return "manifest_declaration"
        if (kind == "application" || kind == "provider") return "manifest_$kind"
        if (kind !in activityKinds && kind != "receiver") return null
        var filter = false
        var main = false
        var launcher = false
        for (j in i + 1 until nodes.size) {
            if (j % 128 == 0) checkpoint()
            val child = nodes[j]
            if (child.depth <= 2) break
            if (child.depth == 3) {
                filter = child.namespace == null && child.name == "intent-filter"
                launcher = false
                main = false
            }
            if (!filter || child.depth != 4 || child.namespace != null) continue
            when (child.name) {
                "action" -> when (child.literal("name")) {
                    "android.intent.action.MAIN" -> main = true
                    "android.intent.action.BOOT_COMPLETED", "android.intent.action.LOCKED_BOOT_COMPLETED" ->
                        if (kind == "receiver") return "boot_receiver"
                    null -> page.skip(MANIFEST_FILE, "unresolved_filter_action")
                }
                "category" -> when (child.literal("name")) {
                    "android.intent.category.LAUNCHER", "android.intent.category.LEANBACK_LAUNCHER" -> launcher = true
                    null -> page.skip(MANIFEST_FILE, "unresolved_filter_category")
                }
            }
            if (main && launcher && kind in activityKinds) return "launcher_filter"
        }
        return null
    }
    var app: ApkManifestElement? = null
    var provider: ComponentRoot? = null
    val activities = hashSetOf<String>()
    for ((i, node) in nodes.withIndex()) {
        if (i % 128 == 0) checkpoint()
        if (node.depth <= 2) provider = null
        if (node.depth == 1) app = node.takeIf { it.namespace == null && it.name == "application" }
        if (app == null || node.namespace != null) continue
        if (startup && (app.literal("enabled") == "false" || node.literal("enabled") == "false")) continue
        val metadata = startup && node.depth == 3 && provider?.owner == "androidx.startup.InitializationProvider" && node.name == "meta-data"
        val unresolved = metadata && node.attributes.any { it.namespace == ANDROID_NAMESPACE && it.name == "value" && it.referenceId != null }
        val initializer = metadata && (unresolved || node.literal("value") == "androidx.startup")
        if (node !== app && !initializer && (node.depth != 2 || node.name !in componentKinds)) continue
        if (node === app && node.attributes.none { it.namespace == ANDROID_NAMESPACE && it.name == "name" }) continue
        val name = qualified(node.literal("name"))
        val owner = if (node.name == "activity-alias") qualified(node.literal("targetActivity")) else name
        if (owner == null || name == null) {
            page.skip(MANIFEST_FILE, "unresolved_component_name")
            continue
        }
        if (node.name == "activity") activities.add(name)
        val source = when {
            unresolved -> {
                page.skip(MANIFEST_FILE, "unresolved_initializer_value")
                "initializer_metadata_candidate"
            }
            initializer -> "androidx_startup_metadata"
            else -> entrySource(i, node.name) ?: continue
        }
        if (roots.size >= MAX_COMPONENTS) {
            page.skip(MANIFEST_FILE, "component_limit")
            break
        }
        val root = ComponentRoot(if (initializer) "initializer" else node.name, name, owner, i,
            provider?.process ?: node.literal("process") ?: app.literal("process"), source)
        if (node.name == "provider") provider = root
        roots.add(root)
    }
    roots.removeAll { root ->
        val missing = root.type == "activity-alias" && root.owner !in activities
        if (missing) page.skip(MANIFEST_FILE, "unresolved_alias_target")
        missing
    }
    return roots
}

private class CallbackDef(val method: MethodKey, val part: DexAnalysisIndex, val id: Int)
private class CallbackRoot(val component: ComponentRoot, val definition: CallbackDef) {
    val visited = hashSetOf(definition.method)
}
private class ChainStep(val root: CallbackRoot, val method: MethodKey, val previous: ChainStep?)

internal fun ApkStudy.startup() = componentCallbacks(startup = true)
internal fun ApkStudy.lifecycle() = componentCallbacks(startup = false)

private fun ApkStudy.componentCallbacks(startup: Boolean) {
    checkpoint()
    val roots = manifestRoots(startup)
    if (startup && roots.isEmpty()) return
    val parents = linkedMapOf<String, String>()
    val duplicates = hashSetOf<String>()
    var chars = 6_000_000
    for (part in parts) {
        if (!part.classesComplete) page.skip(part.dex, "partial_classes")
        if (!part.callsComplete) page.skip(part.dex, "partial_calls")
        page.dynamicCalls += part.dynamicCalls
        part.relations { owner, parent, iface ->
            if (iface || chars < 0) return@relations
            chars -= owner.length + parent.length
            if (chars < 0 || parents.size >= 100_000) {
                chars = -1
                page.skip(part.dex, "hierarchy_limit")
            } else if (parents.put(owner, parent) != null) {
                duplicates.add(owner)
                page.ambiguous = true
                page.skip(part.dex, "duplicate_class_definition")
            }
        }
    }
    if (!startup) {
        val fragments = fragmentBases.toMutableSet()
        for ((i, owner) in parents.keys.withIndex()) {
            if (i % 128 == 0) checkpoint()
            if (owner in fragmentBases || owner in duplicates) continue
            var base = owner
            var depth = 0
            while (depth++ < 24 && base !in fragments && base !in duplicates) base = parents[base] ?: break
            if (base !in fragments) continue
            if (roots.size >= MAX_COMPONENTS) {
                page.skip("DEX", "component_limit")
                break
            }
            fragments.add(owner)
            roots.add(ComponentRoot("fragment", owner, owner, null, null, "dex_fragment_subclass"))
        }
    }
    val owners = hashSetOf<String>()
    for (root in roots) {
        checkpoint()
        var current = root.owner
        val seen = hashSetOf<String>()
        while (current.isNotEmpty()) {
            if (current in duplicates) break
            if (!seen.add(current)) {
                page.skip("DEX", "cyclic_inheritance")
                break
            }
            if (seen.size > 24) {
                page.skip("DEX", "inheritance_depth_limit")
                break
            }
            if (current != root.owner) root.ancestors.add(current)
            val base = parents[current]
            if (base == null) {
                if (!current.startsWith("android.") && current != "java.lang.Object" && current !in fragmentBases) {
                    page.skip("DEX", if (current == root.owner) "component_definition_missing" else "superclass_missing")
                }
                break
            }
            owners.add(current)
            current = base
        }
        if (root.matches(request.query)) page.add {
            put("kind", "component")
            component(root)
            put("className", root.owner)
            put("superclasses", JsonArray(root.ancestors.map(::JsonPrimitive)))
            put("definitionFound", root.owner in owners)
        }
    }
    if (owners.isEmpty()) return
    val hashes = owners.mapTo(hashSetOf()) { it.hashCode() }
    val definitions = hashMapOf<String, MutableMap<String, CallbackDef>>()
    var count = 0
    for (part in parts) part.methods(hashes) { id, method, flags ->
        if (flags == -1 || method.owner !in owners || flags and 0x400 != 0 || method.descriptor.length > 192) return@methods
        val signature = method.name + method.descriptor
        if (signature !in callbackSignatures) return@methods
        if (method.name == "<clinit>") {
            if (!startup || flags and 8 == 0) return@methods
        } else if (flags and 0xa != 0) return@methods
        if (++count > MAX_CALLBACKS) {
            page.skip(part.dex, "callback_definition_limit")
            return@methods
        }
        definitions.getOrPut(method.owner) { linkedMapOf() }[signature] = CallbackDef(method, part, id)
    }
    val frontier = linkedMapOf<MethodKey, MutableList<ChainStep>>()
    count = 0
    for (root in roots) {
        checkpoint()
        val wanted = (if (startup) launchCallbacks else lifecycleCallbacks).getValue(root.kind)
        val resolved = hashSetOf<String>()
        for (owner in listOf(root.owner) + root.ancestors) {
            val declared = definitions[owner] ?: continue
            for ((signature, def) in declared) {
                val constructor = startup && owner == root.owner && (signature == "<init>()V" || signature == "<clinit>()V")
                if (!constructor && signature !in wanted || !resolved.add(signature)) continue
                if (++count > MAX_CALLBACKS) {
                    page.skip(def.part.dex, "callback_limit")
                    return
                }
                if (def.part.codeOffset(def.id) <= 0) page.skip(def.part.dex, "callback_body_unavailable")
                if (root.matches(request.query) || signature.contains(request.query, true)) page.add {
                    put("kind", if (startup) "entry" else "callback")
                    component(root)
                    methodFields(def.method)
                    put("inherited", owner != root.owner)
                    put("dex", def.part.dex)
                    put("methodIndex", def.id)
                    put("depth", 0)
                }
                frontier.getOrPut(def.method) { mutableListOf() }.add(ChainStep(CallbackRoot(root, def), def.method, null))
            }
        }
    }
    followCallbacks(frontier, duplicates, startup)
}

private fun ApkStudy.followCallbacks(
    initial: Map<MethodKey, List<ChainStep>>, duplicates: Set<String>, startup: Boolean,
) {
    var frontier = initial
    val depth = if (startup) request.depth else 1
    val query = request.query
    var remaining = MAX_CHAIN_EDGES
    var text = 2_000_000
    for (level in 1..depth) {
        if (frontier.isEmpty()) break
        val next = linkedMapOf<MethodKey, MutableList<ChainStep>>()
        val hashes = frontier.keys.mapTo(hashSetOf()) { it.owner.hashCode() }
        for (part in parts) {
            checkpoint()
            val callers = hashMapOf<Int, List<ChainStep>>()
            part.methods(hashes) { id, key, flags ->
                if (flags != -1) frontier[key]?.let { callers[id] = it }
            }
            if (callers.isEmpty()) continue
            part.sites(strings = false) { caller, address, op, target, _ ->
                if (remaining < 0) return@sites
                val steps = callers[caller] ?: return@sites
                val callee = part.method(target)
                text -= callee.owner.length + callee.name.length + callee.descriptor.length
                if (text < 0) {
                    remaining = -1
                    return@sites
                }
                if (callee.descriptor.length > 1536) {
                    page.skip(part.dex, "chain_signature_limit")
                    return@sites
                }
                val cost = if (startup) callee.startupCost() else null
                for (step in steps) {
                    if (--remaining < 0) return@sites
                    if (remaining % 128 == 0) checkpoint()
                    val entry = step.root.definition.method
                    val root = step.root.component
                    if (query.isEmpty() || root.matches(query) || entry.name.contains(query, true) ||
                        step.method.matchesCallback(query) || callee.matchesCallback(query) || cost?.contains(query, true) == true) page.add {
                        put("kind", if (startup) "startup_call" else "callback_call")
                        component(root)
                        put("callback", entry.name)
                        put("callbackClass", entry.owner)
                        put("inherited", entry.owner != root.owner)
                        put("dex", part.dex)
                        put("methodIndex", caller)
                        methodFields(step.method)
                        put("address", address)
                        put("depth", level)
                        put("opcode", dexOpcode(op, "040")?.mnemonic)
                        put("superCall", op == 0x6f || op == 0x75)
                        put("calleeClass", callee.owner)
                        put("calleeName", callee.name)
                        put("calleeDescriptor", callee.descriptor)
                        if (startup) {
                            put("potentiallyExpensive", cost != null)
                            if (cost != null) put("potentialCost", cost)
                            val path = generateSequence(step) { it.previous }.map { it.method }.toList().asReversed() + callee
                            put("path", JsonArray(path.map { buildJsonObject { methodFields(it) } }))
                        }
                    }
                    if (level < depth && callee.owner !in duplicates && step.root.visited.add(callee)) {
                        next.getOrPut(callee) { mutableListOf() }.add(ChainStep(step.root, callee, step))
                    }
                }
            }
            if (remaining < 0) {
                page.skip(part.dex, if (text < 0) "chain_text_limit" else "chain_edge_limit")
                return
            }
        }
        frontier = next
    }
}

private fun MethodKey.matchesCallback(query: String) = owner.contains(query, true) || name.contains(query, true) || descriptor.contains(query, true)

private fun MethodKey.startupCost(): String? = when {
    owner in setOf("java.lang.System", "java.lang.Runtime") && name in setOf("loadLibrary", "load") -> "native_load"
    owner in setOf("java.lang.Thread", "android.os.SystemClock") && name in setOf("sleep", "join") -> "thread_wait"
    owner == "java.lang.Object" && name == "wait" || owner.startsWith("java.util.concurrent.") &&
        (name == "await" || name == "join" || name == "take" || name == "get" && "Future" in owner) -> "thread_wait"
    owner.startsWith("kotlinx.coroutines.") && name == "runBlocking" -> "thread_wait"
    owner.startsWith("java.net.") && name in setOf("openStream", "connect", "getInputStream", "getOutputStream", "getResponseCode", "getByName") ||
        owner.startsWith("okhttp3.") && name == "execute" -> "network_io"
    owner.startsWith("android.database.sqlite.") || owner.startsWith("androidx.sqlite.") || owner.startsWith("androidx.room.") ->
        if (name in setOf("openDatabase", "openOrCreateDatabase", "getWritableDatabase", "getReadableDatabase", "query", "rawQuery", "execSQL", "build", "beginTransaction")) "database" else null
    owner.startsWith("java.io.") && (name in setOf("read", "write", "readLine", "flush", "sync", "listFiles") ||
        name == "<init>" && owner in setOf("java.io.FileInputStream", "java.io.FileOutputStream", "java.io.RandomAccessFile")) -> "file_io"
    owner == "java.nio.file.Files" || owner == "android.content.SharedPreferences\$Editor" && name == "commit" ||
        owner == "android.content.Context" && name == "getSharedPreferences" -> "file_io"
    owner == "android.graphics.BitmapFactory" && name.startsWith("decode") -> "bitmap_decode"
    else -> null
}
