package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val callbackNames = setOf(
    "run", "call", "invoke", "invokeSuspend", "doWork", "startWork", "handleMessage", "doInBackground",
    "createFromParcel", "newArray", "getView", "getItem", "getItemCount", "getCount", "getItemId",
    "equals", "hashCode", "toString", "compareTo", "finalize", "readObject", "writeObject", "readResolve",
)

private fun MethodKey.reflectiveApi() = when (owner) {
    "java.lang.Class" -> name == "getMethod" || name == "getDeclaredMethod" || name == "getMethods" || name == "getDeclaredMethods"
    "java.lang.reflect.Method" -> name == "invoke"
    "java.lang.invoke.MethodHandles\$Lookup" -> name.startsWith("find") || name.startsWith("unreflect")
    "kotlin.reflect.KCallable" -> name == "call" || name == "callBy"
    else -> false
}

private class Definition(val dex: String, val id: Int, val flags: Int) {
    val virtual get() = flags and 0x0a == 0
    fun callback(method: MethodKey): Boolean {
        if (method.name == "main" && method.descriptor == "([Ljava/lang/String;)V") return true
        if (method.name == "readObject" || method.name == "writeObject" || method.name == "readResolve") return true
        return virtual && (method.name in callbackNames || method.name.startsWith("on") &&
            method.name.getOrNull(2)?.isUpperCase() == true || flags and 1 != 0 && method.descriptor == "(Landroid/view/View;)V")
    }
}

private class NameLiteral(val dex: String, val id: Int, val address: Int, val inReflectionCaller: Boolean)

internal fun ApkStudy.deadCode() {
    val candidates = linkedMapOf<MethodKey, Definition?>()
    val names = hashSetOf<String>()
    var definitionBudget = 5_000_000
    var referenceBudget = 32_000_000
    var partial = parts.size != archive.dex.size
    for (part in parts) {
        checkpoint()
        if (!part.callsComplete || !part.stringsComplete) {
            partial = true
            page.skip(part.dex, if (!part.callsComplete) "partial_calls" else "partial_literals")
        }
        page.dynamicCalls += part.dynamicCalls
        if (definitionBudget < 0) continue
        part.methods { id, method, flags ->
            if (definitionBudget < 0 || flags and 0x500 != 0 || part.codeOffset(id) <= 0 || method.name.startsWith('<')) return@methods
            if (request.query.isNotEmpty() && !"${method.owner}.${method.name}${method.descriptor}".contains(request.query, true)) return@methods
            definitionBudget -= method.owner.length + method.name.length + method.descriptor.length
            if (candidates.size >= 80_000 || definitionBudget < 0) {
                partial = true
                definitionBudget = -1
                return@methods page.skip(part.dex, "method_definition_limit")
            }
            if (method in candidates) {
                candidates[method] = null
                page.ambiguous = true
            } else {
                candidates[method] = Definition(part.dex, id, flags)
                names.add(method.name)
            }
        }
    }
    val literals = hashMapOf<String, NameLiteral>()
    var reflection = false
    var calls = 0
    for (part in parts) {
        checkpoint()
        val targets = BooleanArray(part.count)
        val reflectionApi = BooleanArray(part.count)
        val reflectionCallers = BooleanArray(part.count)
        part.sites(strings = false) { caller, _, _, target, _ ->
            if (referenceBudget < 0) return@sites
            calls++
            if (!targets[target]) {
                targets[target] = true
                val method = part.method(target)
                referenceBudget -= method.owner.length + method.name.length + method.descriptor.length
                candidates.remove(method)
                reflectionApi[target] = method.reflectiveApi()
            }
            if (reflectionApi[target]) reflectionCallers[caller] = true
        }
        if (reflectionCallers.any { it }) {
            reflection = true
            page.skip(part.dex, "reflective_dispatch")
        }
        part.sites(strings = true) { caller, address, _, _, text ->
            if (text == null || text.length > 512 || text !in names) return@sites
            val old = literals[text]
            if (old == null || !old.inReflectionCaller && reflectionCallers[caller]) {
                literals[text] = NameLiteral(part.dex, caller, address, reflectionCallers[caller])
            }
        }
        if (referenceBudget < 0) {
            partial = true
            page.skip(part.dex, "method_reference_limit")
            break
        }
    }
    val incomplete = partial || page.dynamicCalls > 0 || page.ambiguous
    for (review in listOf(false, true)) {
        for ((i, entry) in candidates.entries.withIndex()) {
            if (i % 256 == 0) checkpoint()
            val method = entry.key
            val def = entry.value ?: continue
            val literal = literals[method.name]
            val callback = def.callback(method)
            if (review != (callback || literal != null)) continue
            page.add {
                put("kind", if (review) "review_only" else "unreferenced_method_candidate")
                put("dex", def.dex)
                put("methodIndex", def.id)
                methodFields(method)
                put("accessFlags", def.flags)
                put("evidence", "no_declared_invoke_target_in_scanned_dex")
                put("invokeSitesScanned", calls)
                put("partialScan", incomplete)
                put("possibleFrameworkCallback", callback)
                put("possibleVirtualDispatch", def.virtual)
                put("reflectionApiObserved", reflection)
                if (literal != null) put("methodNameLiteral", buildJsonObject {
                    put("dex", literal.dex)
                    put("methodIndex", literal.id)
                    put("address", literal.address)
                    put("reflectionApiInSameMethod", literal.inReflectionCaller)
                })
                put("confidence", if (incomplete || review || reflection || def.virtual) "low" else "static_only")
            }
        }
    }
}
