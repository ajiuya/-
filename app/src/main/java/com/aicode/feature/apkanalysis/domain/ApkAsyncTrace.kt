package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val ASYNC_MAX_METHODS = 512
private const val ASYNC_MAX_SITES = 2048
private const val ASYNC_MAX_TYPES = 4096
private const val RECEIVER = -1
private const val LAST_PARAMETER = -2
private const val OBJECT = "Ljava/lang/Object;"
private const val RUNNABLE = "Ljava/lang/Runnable;"
private const val CALLABLE = "Ljava/util/concurrent/Callable;"
private const val TIME_UNIT = "Ljava/util/concurrent/TimeUnit;"
private const val FUTURE = "Ljava/util/concurrent/Future;"
private const val SCHEDULED = "Ljava/util/concurrent/ScheduledFuture;"
private const val CONTINUATION = "Lkotlin/coroutines/Continuation;"
private const val CONTEXT = "Lkotlin/coroutines/CoroutineContext;"
private const val SCOPE = "Lkotlinx/coroutines/CoroutineScope;"
private const val START = "Lkotlinx/coroutines/CoroutineStart;"
private const val FUNCTION2 = "Lkotlin/jvm/functions/Function2;"
private const val FUNCTION3 = "Lkotlin/jvm/functions/Function3;"
private const val FLOW = "Lkotlinx/coroutines/flow/Flow;"
private const val COLLECTOR = "Lkotlinx/coroutines/flow/FlowCollector;"
private const val MESSAGE = "Landroid/os/Message;"
private const val HANDLER_CALLBACK = "Landroid/os/Handler\$Callback;"
private const val SUSPEND_SIGNATURE = "($OBJECT)$OBJECT"

private data class CallbackContract(val type: String, val method: String, val descriptor: String)
private val runnable = CallbackContract("java.lang.Runnable", "run", "()V")
private val callable = CallbackContract("java.util.concurrent.Callable", "call", "()$OBJECT")
private val continuation = CallbackContract("kotlin.coroutines.Continuation", "resumeWith", "($OBJECT)V")
private val function2 = CallbackContract("kotlin.jvm.functions.Function2", "invoke", "($OBJECT$OBJECT)$OBJECT")
private val function3 = CallbackContract("kotlin.jvm.functions.Function3", "invoke", "($OBJECT$OBJECT$OBJECT)$OBJECT")
private val collector = CallbackContract("kotlinx.coroutines.flow.FlowCollector", "emit", "($OBJECT$CONTINUATION)$OBJECT")
private val handlerCallback = CallbackContract("android.os.Handler\$Callback", "handleMessage", "($MESSAGE)Z")
private val handler = CallbackContract("android.os.Handler", "handleMessage", "($MESSAGE)V")
private val suspendBases = setOf("kotlin.coroutines.jvm.internal.SuspendLambda", "kotlin.coroutines.jvm.internal.RestrictedSuspendLambda",
    "kotlin.coroutines.jvm.internal.ContinuationImpl", "kotlin.coroutines.jvm.internal.RestrictedContinuationImpl",
    "kotlin.coroutines.jvm.internal.BaseContinuationImpl")
private val executorOwners = setOf("Executor", "ExecutorService", "AbstractExecutorService", "ThreadPoolExecutor",
    "ScheduledExecutorService", "ScheduledThreadPoolExecutor", "ForkJoinPool")
private val flowOwners = setOf("Flow", "StateFlow", "SharedFlow", "MutableStateFlow", "MutableSharedFlow")

private class AsyncSpec(
    val kind: String, val parameter: Int, val contract: CallbackContract, val static: Boolean? = false,
    val upstream: Int? = null,
) {
    val coroutines get() = kind == "coroutine" || kind == "continuation" || kind == "flow"
    fun accepts(section: String) = section == "all" || (section == "coroutines") == coroutines
}

private fun MethodKey.executor(): AsyncSpec? {
    if (owner.substringBeforeLast('.') != "java.util.concurrent" || owner.substringAfterLast('.') !in executorOwners) return null
    val callback = when (name) {
        "execute" -> if (descriptor == "($RUNNABLE)V") runnable else null
        "submit" -> when (descriptor) {
            "($RUNNABLE)$FUTURE", "($RUNNABLE$OBJECT)$FUTURE" -> runnable
            "($CALLABLE)$FUTURE" -> callable
            else -> null
        }
        "schedule" -> when (descriptor) {
            "(${RUNNABLE}J$TIME_UNIT)$SCHEDULED" -> runnable
            "(${CALLABLE}J$TIME_UNIT)$SCHEDULED" -> callable
            else -> null
        }
        "scheduleAtFixedRate", "scheduleWithFixedDelay" -> if (descriptor == "(${RUNNABLE}JJ$TIME_UNIT)$SCHEDULED") runnable else null
        else -> null
    }
    return callback?.let { AsyncSpec("executor", 0, it) }
}

private fun MethodKey.android(): AsyncSpec? = when {
    owner == "android.os.Handler" -> when {
        name == "post" && descriptor == "($RUNNABLE)Z" || name == "postAtFrontOfQueue" && descriptor == "($RUNNABLE)Z" ||
            (name == "postDelayed" || name == "postAtTime") && (descriptor == "(${RUNNABLE}J)Z" || descriptor == "($RUNNABLE${OBJECT}J)Z") ->
            AsyncSpec("handler", 0, runnable)
        name == "<init>" && descriptor == "($HANDLER_CALLBACK)V" -> AsyncSpec("handler", 0, handlerCallback)
        name == "<init>" && descriptor == "(Landroid/os/Looper;$HANDLER_CALLBACK)V" -> AsyncSpec("handler", 1, handlerCallback)
        name == "sendMessage" && descriptor == "($MESSAGE)Z" || name == "sendEmptyMessage" && descriptor == "(I)Z" ||
            (name == "sendMessageDelayed" || name == "sendMessageAtTime") && descriptor == "(${MESSAGE}J)Z" ->
            AsyncSpec("handler", RECEIVER, handler)
        else -> null
    }
    owner == "android.view.View" && (name == "post" && descriptor == "($RUNNABLE)Z" ||
        name == "postDelayed" && descriptor == "(${RUNNABLE}J)Z" || name == "postOnAnimation" && descriptor == "($RUNNABLE)V") ->
        AsyncSpec("view_post", 0, runnable)
    owner == "android.app.Activity" && name == "runOnUiThread" && descriptor == "($RUNNABLE)V" -> AsyncSpec("ui_thread", 0, runnable)
    owner.startsWith("android.") && name == "setOnClickListener" && descriptor == "(Landroid/view/View\$OnClickListener;)V" ->
        AsyncSpec("listener", 0, CallbackContract("android.view.View\$OnClickListener", "onClick", "(Landroid/view/View;)V"))
    owner.startsWith("android.") && name == "setOnLongClickListener" && descriptor == "(Landroid/view/View\$OnLongClickListener;)V" ->
        AsyncSpec("listener", 0, CallbackContract("android.view.View\$OnLongClickListener", "onLongClick", "(Landroid/view/View;)Z"))
    owner == "androidx.lifecycle.LiveData" || owner == "androidx.lifecycle.MutableLiveData" -> {
        val observer = CallbackContract("androidx.lifecycle.Observer", "onChanged", "($OBJECT)V")
        when {
            name == "observe" && descriptor == "(Landroidx/lifecycle/LifecycleOwner;Landroidx/lifecycle/Observer;)V" -> AsyncSpec("observer", 1, observer)
            name == "observeForever" && descriptor == "(Landroidx/lifecycle/Observer;)V" -> AsyncSpec("observer", 0, observer)
            else -> null
        }
    }
    else -> null
}

private fun MethodKey.coroutines(): AsyncSpec? {
    if (owner == "kotlinx.coroutines.BuildersKt" || owner.startsWith("kotlinx.coroutines.BuildersKt__")) {
        val method = name.removeSuffix("\$default")
        val mask = if (method == name) "" else "I$OBJECT"
        val result = if (method == "launch") "Lkotlinx/coroutines/Job;" else "Lkotlinx/coroutines/Deferred;"
        if ((method == "launch" || method == "async") && descriptor == "($SCOPE$CONTEXT$START$FUNCTION2$mask)$result") {
            return AsyncSpec("coroutine", 3, function2, true)
        }
        if (method == "runBlocking" && descriptor == "($CONTEXT$FUNCTION2$mask)$OBJECT" ||
            name == "withContext" && descriptor == "($CONTEXT$FUNCTION2$CONTINUATION)$OBJECT") return AsyncSpec("coroutine", 1, function2, true)
    }
    if ((owner == "kotlinx.coroutines.CoroutineScopeKt" && name == "coroutineScope" ||
            owner == "kotlinx.coroutines.SupervisorKt" && name == "supervisorScope") && descriptor == "($FUNCTION2$CONTINUATION)$OBJECT") {
        return AsyncSpec("coroutine", 0, function2, true)
    }
    if (owner.substringBeforeLast('.') == "kotlinx.coroutines.flow") {
        val type = owner.substringAfterLast('.')
        if (type in flowOwners && name == "collect" && descriptor == "($COLLECTOR$CONTINUATION)$OBJECT") return AsyncSpec("flow", 0, collector, upstream = RECEIVER)
        if (type == "FlowKt" || type.startsWith("FlowKt__")) {
            when {
                (name == "flow" || name == "callbackFlow" || name == "channelFlow") && descriptor == "($FUNCTION2)$FLOW" ->
                    return AsyncSpec("flow", 0, function2, true)
                (name == "collect" || name == "collectLatest") && descriptor == "($FLOW$FUNCTION2$CONTINUATION)$OBJECT" ->
                    return AsyncSpec("flow", 1, function2, true, 0)
                (name == "map" || name == "filter" || name == "onEach" || name == "onStart" || name == "flatMapLatest") &&
                    descriptor == "($FLOW$FUNCTION2)$FLOW" -> return AsyncSpec("flow", 1, function2, true, 0)
                (name == "transform" || name == "catch" || name == "onCompletion" || name == "transformLatest") &&
                    descriptor == "($FLOW$FUNCTION3)$FLOW" -> return AsyncSpec("flow", 1, function3, true, 0)
                name == "launchIn" && descriptor == "($FLOW$SCOPE)Lkotlinx/coroutines/Job;" ->
                    return AsyncSpec("flow", 0, CallbackContract("kotlinx.coroutines.flow.Flow", "collect", "($COLLECTOR$CONTINUATION)$OBJECT"), true, 0)
            }
        }
    }
    if (owner == continuation.type && name == continuation.method && descriptor == continuation.descriptor) return AsyncSpec("continuation", RECEIVER, continuation)
    val suffix = "$CONTINUATION)$OBJECT"
    if (descriptor.endsWith(suffix) && descriptor.getOrNull(descriptor.length - suffix.length - 1) != '[') {
        return AsyncSpec("continuation", LAST_PARAMETER, continuation, null)
    }
    return null
}

private fun MethodKey.asyncSpec(): AsyncSpec? = when {
    owner.startsWith("java.util.concurrent.") -> executor()
    owner == "java.lang.Thread" && name == "<init>" && (descriptor == "($RUNNABLE)V" || descriptor == "(${RUNNABLE}Ljava/lang/String;)V") ->
        AsyncSpec("thread_constructor", 0, runnable)
    owner == "java.lang.Thread" && name == "start" && descriptor == "()V" -> AsyncSpec("thread_start", RECEIVER, runnable)
    owner.startsWith("android.") || owner.startsWith("androidx.lifecycle.") -> android()
    owner == "retrofit2.Call" && name == "enqueue" && descriptor == "(Lretrofit2/Callback;)V" ->
        AsyncSpec("callback", 0, CallbackContract("retrofit2.Callback", "onResponse", "(Lretrofit2/Call;Lretrofit2/Response;)V"))
    owner == "okhttp3.Call" && name == "enqueue" && descriptor == "(Lokhttp3/Callback;)V" ->
        AsyncSpec("callback", 0, CallbackContract("okhttp3.Callback", "onResponse", "(Lokhttp3/Call;Lokhttp3/Response;)V"))
    else -> coroutines()
}

private class Registration(
    val caller: ValueLocation, val call: ValueCall, val spec: AsyncSpec, val index: Int,
    val operand: ValueOperand, val upstream: ValueOperand?,
)

internal fun ApkStudy.asyncTrace() {
    val preferred = mutableListOf<ValueLocation>()
    val others = mutableListOf<ValueLocation>()
    val query = request.query
    val dexSizes = archive.dex.associate { it.file.path to it.file.bytes }
    var names = 48_000_000
    var calls = 2_000_000
    for (part in parts) {
        checkpoint()
        if (!part.callsComplete || !part.classesComplete) page.skip(part.dex, "partial_references")
        page.dynamicCalls += part.dynamicCalls
        // Large DEX shards are indexable but cannot supply method bodies to ValueDecoder.
        if (dexSizes.getValue(part.dex) > MAX_DEX_BYTES) {
            page.skip(part.dex, "trace_dex_limit")
            continue
        }
        val candidates = arrayOfNulls<Boolean>(part.count)
        val selected = BooleanArray(part.count)
        part.sites(strings = false) { id, _, opcode, target, _ ->
            if (--calls < 0 || names < 0 || opcode >= 0xfa || selected[id]) return@sites
            val match = candidates[target] ?: run {
                val key = part.method(target)
                names -= key.owner.length + key.name.length + key.descriptor.length
                (key.asyncSpec()?.accepts(request.section) == true).also { candidates[target] = it }
            }
            if (!match) return@sites
            selected[id] = true
            if (preferred.size == ASYNC_MAX_METHODS || query.isEmpty() && others.size == ASYNC_MAX_METHODS) {
                page.skip(part.dex, "async_method_limit")
                return@sites
            }
            val caller = part.method(id)
            names -= caller.owner.length + caller.name.length + caller.descriptor.length
            val prioritized = query.isNotEmpty() && (caller.owner.contains(query, true) || caller.name.contains(query, true))
            if (preferred.size + others.size == ASYNC_MAX_METHODS) {
                if (!prioritized) {
                    page.skip(part.dex, "async_method_limit")
                    return@sites
                }
                page.skip(others.removeAt(others.lastIndex).dex, "async_method_limit")
            }
            val location = ValueLocation(part.dex, id, caller)
            if (prioritized) preferred.add(location) else others.add(location)
        }
        if (names < 0 || calls < 0) {
            page.skip(part.dex, "async_scan_limit")
            break
        }
    }
    val sites = mutableListOf<Registration>()
    ValueDecoder(this).decode(preferred + others) { body ->
        for (call in body.calls) {
            checkpoint()
            val spec = call.target.asyncSpec() ?: continue
            if (!spec.accepts(request.section)) continue
            val index = if (spec.parameter == LAST_PARAMETER) call.arguments.lastIndex else spec.parameter
            fun value(slot: Int) = if (slot == RECEIVER) call.receiver else call.arguments.getOrNull(slot)
            val operand = value(index)
            if (operand == null || spec.static != null && spec.static != (call.receiver == null)) {
                page.skip(body.location.dex, "invalid_async_invoke")
                continue
            }
            if (sites.size >= ASYNC_MAX_SITES) {
                page.skip(body.location.dex, "async_site_limit")
                break
            }
            sites.add(Registration(body.location, call, spec, index, operand, spec.upstream?.let(::value)))
        }
    }
    val callbacks = CallbackIndex(this)
    callbacks.collect(sites)
    for (site in sites) {
        checkpoint()
        callbacks.emit(site)
    }
}

private class CallbackIndex(private val study: ApkStudy) {
    private val page = study.page
    private val parents = hashMapOf<String, MutableSet<String>>()
    private val methods = hashMapOf<MethodKey, ValueLocation>()
    private val duplicates = hashSetOf<String>()
    private val classes = hashSetOf<String>()
    private var links = 0

    fun collect(sites: List<Registration>) {
        val types = linkedSetOf<String>()
        val contracts = hashSetOf<Pair<String, String>>()
        for (site in sites) {
            val contract = site.spec.contract
            contracts.add(contract.method to contract.descriptor)
            for (source in site.operand.sources) {
                val type = source.type ?: continue
                if (types.size < ASYNC_MAX_TYPES) types.add(type) else page.skip(site.caller.dex, "callback_type_limit")
            }
        }
        contracts.add("invokeSuspend" to SUSPEND_SIGNATURE)
        var frontier: Set<String> = types.toSet()
        for (depth in 1..4) {
            if (frontier.isEmpty()) break
            val next = linkedSetOf<String>()
            for (part in study.parts) {
                study.checkpoint()
                part.relations { owner, parent, iface ->
                    if (owner !in frontier) return@relations
                    if (!iface && !classes.add(owner)) {
                        duplicates.add(owner)
                        page.ambiguous = true
                        page.skip(part.dex, "ambiguous_callback_class")
                    }
                    if (parent.isEmpty() || parent == "java.lang.Object") return@relations
                    if (++links > 16_384 || types.size >= ASYNC_MAX_TYPES && parent !in types) {
                        page.skip(part.dex, "callback_parent_limit")
                        return@relations
                    }
                    parents.getOrPut(owner) { linkedSetOf() }.add(parent)
                    if (types.add(parent)) next.add(parent)
                }
            }
            frontier = next
        }
        if (types.isEmpty()) return
        val hashes = types.mapTo(hashSetOf()) { it.hashCode() }
        for (part in study.parts) {
            study.checkpoint()
            part.methods(hashes) { id, key, flags ->
                if (flags == -1 || key.owner !in types || (key.name to key.descriptor) !in contracts ||
                    AccessFlags.STATIC.isSet(flags) || AccessFlags.PRIVATE.isSet(flags) || part.codeOffset(id) <= 0) return@methods
                if (methods.size >= 8192) {
                    page.skip(part.dex, "callback_method_limit")
                    return@methods
                }
                if (methods.put(key, ValueLocation(part.dex, id, key)) != null) {
                    duplicates.add(key.owner)
                    page.ambiguous = true
                    page.skip(part.dex, "ambiguous_callback_method")
                }
            }
        }
    }

    private fun target(type: String, contract: CallbackContract): ValueLocation? {
        if (type in duplicates) return null
        val seen = linkedSetOf(type)
        val queue = ArrayDeque<String>()
        queue.add(type)
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            for (parent in parents[item].orEmpty()) {
                if (parent in duplicates) return null
                if (!seen.add(parent)) continue
                if (seen.size > 64) {
                    page.budgetReached = true
                    return null
                }
                queue.add(parent)
            }
        }
        val suspendBase = seen.any { it in suspendBases }
        if (contract == continuation && suspendBase || (contract == function2 || contract == function3) &&
            contract.type in seen && suspendBase) {
            methods[MethodKey(type, "invokeSuspend", SUSPEND_SIGNATURE)]?.let { return it }
        }
        if (contract.type !in seen && !(contract == runnable && "java.lang.Thread" in seen)) return null
        return methods[MethodKey(type, contract.method, contract.descriptor)]
    }

    fun emit(site: Registration) {
        val query = study.request.query
        fun String.hit() = contains(query, ignoreCase = true)
        fun MethodKey.hit() = owner.hit() || name.hit() || descriptor.hit()
        val contract = site.spec.contract
        val call = site.call
        val operand = site.operand
        val match = query.isEmpty() || site.spec.kind.hit() || site.caller.key.owner.hit() || site.caller.key.name.hit() ||
            call.target.hit() || contract.type.hit() || contract.method.hit()
        val types = operand.sources.mapNotNull { it.type }.distinct()
        val matches = types.mapNotNull { type -> target(type, contract) }.distinct()
        val unresolved = matches.size != types.size || operand.unknown || operand.sources.any { it.type == null }
        if (unresolved) page.skip(site.caller.dex, "unresolved_callback")
        fun row(callback: ValueLocation?) {
            if (!match && (if (callback != null) !callback.key.hit() else types.none { it.hit() })) return
            page.add {
                valueLocation(site.caller)
                put("kind", site.spec.kind)
                put("candidate", true)
                put("addressUnit", "code_unit")
                put("address", call.address)
                put("opcode", call.opcode.toString())
                put("callee", buildJsonObject { methodFields(call.target) })
                put("contract", contract.type)
                put("callbackOperand", if (site.index == RECEIVER) "receiver" else "argument")
                if (site.index >= 0) put("parameterIndex", site.index)
                valueEvidence(operand, includeTypes = true)
                if (site.upstream != null) put("upstream", buildJsonObject { valueEvidence(site.upstream) })
                if (callback != null) {
                    put("callback", buildJsonObject { valueLocation(callback) })
                    val allocation = operand.sources.any { it.type == callback.key.owner && it.opcode == Opcode.NEW_INSTANCE }
                    put("evidence", if (allocation) "invoke_allocation_and_callback_contract" else "invoke_declared_type_and_callback_contract")
                } else put("evidence", "invoke_and_callback_prototype")
                put("unresolved", unresolved)
                put("uncertainty", when {
                    callback == null -> "callback_target_unknown"
                    operand.ambiguous -> "multiple_or_unknown_origins"
                    else -> "runtime_dispatch_and_order_unknown"
                })
            }
        }
        if (matches.isEmpty()) row(null) else matches.forEach(::row)
    }
}
