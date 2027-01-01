package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

internal fun ApkStudy.traceLines(visit: (String) -> Unit) {
    val log = extras.getValue(requireNotNull(request.logPath))
    log.bufferedReader().useLines { lines ->
        for ((index, raw) in lines.withIndex()) {
            if (index % 128 == 0) checkpoint()
            if (index >= 150_000) {
                page.skip("log", "line_count_limit")
                break
            }
            if (raw.length > 8192) {
                page.skip("log", "line_size_limit")
                visit("")
            } else visit(raw.removePrefix("\uFEFF").trim())
        }
    }
}

internal data class ApkTraceName(val owner: String, val member: String) {
    companion object {
        fun parse(label: String): ApkTraceName? {
            if (label.length !in 3..2048) return null
            val name = label.substringBefore('(')
            val qualified = when {
                name.startsWith('L') && ";->" in name -> name.drop(1).replace(";->", ".").replace('/', '.')
                else -> name.replace('#', '.')
            }
            val split = qualified.lastIndexOf('.')
            if (split !in 1..512 || qualified.length - split !in 2..513) return null
            if (qualified.any { !it.isLetterOrDigit() && it !in "_.$-<>" }) return null
            return ApkTraceName(qualified.take(split), qualified.substring(split + 1))
        }
    }
}

internal class ApkTraceMatch(val dex: String, val index: Int, val method: MethodKey) {
    var count = 1
}

internal fun ApkStudy.traceMethods(names: Set<ApkTraceName>): Map<ApkTraceName, ApkTraceMatch> {
    if (names.isEmpty()) return emptyMap()
    val owners = names.mapTo(hashSetOf()) { it.owner.hashCode() }
    val matches = hashMapOf<ApkTraceName, ApkTraceMatch>()
    var remaining = 1_000_000
    for (part in parts) {
        if (!part.membersComplete) page.skip(part.dex, "partial_members")
        part.methods(owners) { index, method, flags ->
            if (flags == -1) return@methods
            val key = ApkTraceName(method.owner, method.name)
            if (key !in names) return@methods
            val existing = matches[key]
            if (existing != null) {
                existing.count++
                page.ambiguous = true
                page.skip(part.dex, "multiple_method_candidates")
            } else if (method.descriptor.length > remaining) {
                page.skip(part.dex, "descriptor_limit")
            } else {
                remaining -= method.descriptor.length
                matches[key] = ApkTraceMatch(part.dex, index, method)
            }
        }
    }
    return matches
}

internal fun JsonObjectBuilder.traceMethod(match: ApkTraceMatch?) {
    put("methodCandidates", match?.count ?: 0)
    if (match != null) {
        put("className", match.method.owner)
        put("memberName", match.method.name)
        put("methodEvidence", "apk_name_candidate_only")
        if (match.count == 1) {
            put("descriptor", match.method.descriptor)
            put("dex", match.dex)
            put("methodIndex", match.index)
        }
    }
}

private class DumpFrame(val name: ApkTraceName, val line: Int?)
private class DumpThread(val index: Int, val tid: Int?, val main: Boolean, var state: String?) {
    val frames = mutableListOf<DumpFrame>()
    val waits = mutableListOf<DumpWait>()
    val locks = mutableSetOf<Int>()
}
private class DumpWait(val kind: String, val lock: Int?, val holder: Int?, val frame: Int?)
private class DumpEdge(val wait: DumpWait, val owner: DumpThread?, val evidence: String)
private class Dump(val index: Int) {
    val threads = mutableListOf<DumpThread>()
    val lockIds = mutableMapOf<String, Int>()
    val byTid = mutableMapOf<Int, DumpThread>()
    val holders = mutableMapOf<Int, MutableSet<DumpThread>>()

    fun edge(thread: DumpThread, wait: DumpWait, page: AnalysisPage): DumpEdge {
        val explicit = wait.holder?.let { byTid[it] }
        val acquiring = wait.kind == "monitor_enter" || wait.kind == "monitor_reenter"
        val owners = if (acquiring && wait.lock != null) holders[wait.lock].orEmpty() else emptySet()
        val inferred = owners.singleOrNull()
        if (owners.size > 1 || inferred == thread || explicit == thread ||
            wait.holder != null && inferred != null && inferred.tid != wait.holder) {
            page.skip("threads", "conflicting_lock_evidence")
            return DumpEdge(wait, null, "conflict")
        }
        if (wait.holder != null) {
            if (explicit == null) page.skip("threads", "owner_not_dumped")
            return DumpEdge(wait, explicit, "held_by_thread")
        }
        if (inferred != null) return DumpEdge(wait, inferred, "locked_marker")
        if (acquiring) page.skip("threads", "owner_unknown")
        return DumpEdge(wait, null, "not_observed")
    }
}

private val threadId = Regex("(?:^|\\s)tid=([0-9]{1,10})(?:\\s|$)")
private val lockAddress = Regex("<0[xX]([a-fA-F0-9]{1,16})>")
private val lockHolder = Regex("held by thread ([0-9]{1,10})\\b")
private val dumpStates = listOf("Blocked", "Waiting", "TimedWaiting", "Runnable", "Native", "Sleeping", "Suspended", "Monitor")
    .associateBy { it.uppercase() } + ("TIMED_WAITING" to "TimedWaiting")

private fun waitKind(line: String): String? = when {
    line.startsWith("- waiting to lock ") -> "monitor_enter"
    line.startsWith("- waiting to re-lock ") -> "monitor_reenter"
    line.startsWith("- waiting on ") -> "monitor_wait"
    line.startsWith("- parking to wait for ") -> "park"
    line.startsWith("- sleeping on ") -> "sleep"
    else -> null
}

private fun ApkStudy.threadDumps(keepFrames: Boolean): List<Dump> {
    val dumps = mutableListOf<Dump>()
    var dump = Dump(0)
    var current: DumpThread? = null
    var threads = 0
    var annotations = 0
    var frames = 0
    fun boundary() {
        current = null
        if (dump.threads.isNotEmpty()) {
            dumps.add(dump)
            dump = Dump(dumps.size)
        }
    }
    traceLines { line ->
        if (line.startsWith("----- pid ") || line.startsWith("----- end ") || line.startsWith("Cmd line:")) {
            boundary()
        } else if (line.startsWith('"')) {
            current = null
            val end = line.lastIndexOf('"')
            if (end < 1) return@traceLines
            val label = line.substring(1, end)
            val header = line.substring(end + 1).trim()
            val tid = threadId.find(header)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
            val main = label == "main"
            if (tid != null && tid in dump.byTid || main && dump.threads.any { it.main }) {
                page.skip("threads", "implicit_dump_boundary")
                boundary()
            }
            if (++threads > 4096) {
                page.skip("threads", "thread_count_limit")
                return@traceLines
            }
            val state = dumpStates[header.substringAfterLast(' ').uppercase()]
            val thread = DumpThread(dump.threads.size, tid, main, state)
            dump.threads.add(thread)
            if (tid != null) dump.byTid[tid] = thread
            current = thread
        } else {
            val thread = current ?: return@traceLines
            when {
                line.startsWith("java.lang.Thread.State: ") -> {
                    val state = line.substringAfter(": ").substringBefore(' ')
                    thread.state = dumpStates[state] ?: thread.state
                }
                line.startsWith("at ") && keepFrames && thread.main -> {
                    if (++frames > 4096 || thread.frames.size >= 512) {
                        page.skip("main", "frame_count_limit")
                        return@traceLines
                    }
                    val site = line.substringAfter("at ").substringBefore('(').substringAfterLast('/').trim()
                    val name = ApkTraceName.parse(site)
                    if (name == null || '(' !in line || !line.endsWith(')')) {
                        page.skip("main", "unreadable_frame")
                    } else {
                        val number = line.dropLast(1).substringAfterLast(':', "").toIntOrNull()?.takeIf { it >= 0 }
                        thread.frames.add(DumpFrame(name, number))
                    }
                }
                line.startsWith("- ") -> {
                    val held = line.startsWith("- locked ")
                    val kind = waitKind(line)
                    if (!held && kind == null) return@traceLines
                    if (++annotations > 16_384) {
                        page.skip("threads", "lock_count_limit")
                        return@traceLines
                    }
                    val address = lockAddress.find(line)?.groupValues?.get(1)?.lowercase()?.trimStart('0')
                    val lock = address?.takeIf { it.isNotEmpty() }?.let { dump.lockIds.getOrPut(it) { dump.lockIds.size } }
                    if (held) {
                        if (lock == null) page.skip("threads", "unreadable_lock") else thread.locks.add(lock)
                    } else {
                        val owner = lockHolder.find(line)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
                        thread.waits.add(DumpWait(requireNotNull(kind), lock, owner, thread.frames.lastIndex.takeIf { it >= 0 }))
                    }
                }
            }
        }
    }
    boundary()
    for (snapshot in dumps) for (thread in snapshot.threads) {
        checkpoint()
        val released = thread.waits.mapNotNullTo(hashSetOf()) { it.lock }
        for (lock in thread.locks) if (lock !in released) snapshot.holders.getOrPut(lock) { mutableSetOf() }.add(thread)
    }
    return dumps
}

private fun JsonObjectBuilder.waitFields(edge: DumpEdge) {
    put("relation", edge.wait.kind)
    put("lock", edge.wait.lock)
    put("ownerThread", edge.owner?.index)
    put("ownerTid", if (edge.evidence == "conflict") null else edge.wait.holder ?: edge.owner?.tid)
    put("ownerEvidence", edge.evidence)
}

internal fun ApkStudy.threadGraph() {
    var edges = 0
    for (dump in threadDumps(false)) for (thread in dump.threads) {
        for (wait in thread.waits) {
            if (edges++ % 128 == 0) checkpoint()
            val edge = dump.edge(thread, wait, page)
            page.add {
                put("dump", dump.index)
                put("waiterThread", thread.index)
                put("waiterTid", thread.tid)
                put("waiterMain", thread.main)
                put("waiterState", thread.state)
                waitFields(edge)
                put("ownerMain", edge.owner?.main)
                put("ownerState", edge.owner?.state)
            }
        }
    }
    if (edges == 0) page.skip("threads", "no_supported_waits")
}

private val blockingSites = mapOf(
    "java.lang.Object.wait" to "monitor_wait", "java.lang.Thread.sleep" to "sleep",
    "java.lang.Thread.join" to "thread_join", "java.util.concurrent.locks.LockSupport.park" to "park",
    "sun.misc.Unsafe.park" to "park", "jdk.internal.misc.Unsafe.park" to "park",
    "android.os.BinderProxy.transactNative" to "binder_call", "android.os.MessageQueue.nativePollOnce" to "looper_poll",
)

internal fun ApkStudy.anrTrace() {
    val dumps = threadDumps(true)
    val mains = dumps.mapNotNull { dump -> dump.threads.firstOrNull { it.main }?.let { dump to it } }
    if (mains.isEmpty()) page.skip("main", "main_thread_not_found")
    val names = mains.flatMap { (_, main) -> main.frames.map { it.name } }.toSet()
    val methods = traceMethods(names)
    for ((dump, main) in mains) {
        if (main.frames.isEmpty()) page.skip("main", "no_java_frames")
        if (main.waits.size > 1) page.skip("main", "multiple_wait_markers")
        val edge = main.waits.singleOrNull()?.let { dump.edge(main, it, page) }
        for ((index, frame) in main.frames.withIndex()) {
            if (index % 128 == 0) checkpoint()
            val match = methods[frame.name]
            val site = blockingSites["${frame.name.owner}.${frame.name.member}"]
            if (match == null && site == null) page.skip("main", "unresolved_frame")
            page.add {
                put("dump", dump.index)
                put("thread", "main")
                put("tid", main.tid)
                put("state", main.state)
                put("frame", index)
                put("line", frame.line)
                put("frameKind", when { match != null -> "apk_candidate"; site != null -> "platform"; else -> "unresolved" })
                if (site != null) {
                    put("platformSite", site)
                    put("className", frame.name.owner)
                    put("memberName", frame.name.member)
                }
                if (edge != null) {
                    waitFields(edge)
                    put("waitFrame", edge.wait.frame)
                }
                traceMethod(match)
            }
        }
    }
}
