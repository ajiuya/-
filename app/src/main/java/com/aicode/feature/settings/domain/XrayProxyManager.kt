package com.aicode.feature.settings.domain

import android.content.Context
import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.core.net.isConnectionReset
import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.remote.measureXrayLatency
import com.aicode.feature.settings.data.remote.probeXrayNodes
import com.aicode.feature.settings.data.repository.StoredXrayNode
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.data.repository.XrayNodes
import com.aicode.feature.settings.domain.model.XrayNode
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

internal enum class XrayError {
    INVALID_LINK, UNSUPPORTED, LIMIT, DUPLICATE, STORAGE, CORE, START, STOP, SWITCH_RESTORED,
    SWITCH_FAILED, LISTENER, TIMEOUT, TLS, RESPONSE, PROBE
}

internal sealed interface XrayLatency {
    data class Measured(val ms: Long) : XrayLatency
    data object Timeout : XrayLatency
    data object Failed : XrayLatency
}

internal data class XrayNodeOption(val id: String, val name: String, val label: String = name)

internal data class XrayState(
    val nodes: List<XrayNodeOption> = emptyList(),
    val selectedId: String? = null,
    val unreadable: Boolean = false,
    val running: Boolean = false,
    val busy: Boolean = false,
    val testing: Boolean = false,
    val testingAll: Boolean = false,
    val latencies: Map<String, XrayLatency> = emptyMap(),
    val switching: Boolean = false,
    val httpPort: Int? = null,
    val socksPort: Int? = null,
    val latencyMs: Long? = null,
    val error: XrayError? = null,
    val errorLine: Int? = null,
    val imported: Int? = null,
    val skipped: Int = 0
) {
    val saved: Boolean get() = unreadable || nodes.isNotEmpty()
    val name: String? get() = nodes.firstOrNull { it.id == selectedId }?.name
}

@Singleton
internal class XrayProxyManager(
    private val store: XrayNodeStore,
    private val core: XrayCore,
    private val scope: CoroutineScope,
    private val publish: (LoopbackProxy?) -> Unit,
    private val measure: suspend (LoopbackProxy, Long) -> Long,
    private val measureAll: (List<String>) -> Flow<IntArray>
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        store: XrayNodeStore,
        client: OkHttpClient
    ) : this(
        store, XrayCore(), CoroutineScope(SupervisorJob() + Dispatchers.IO),
        { proxy ->
            AppProxy.embedded = proxy
            client.connectionPool.evictAll()
            if (proxy == null) TaskKeepaliveController.release(context, OWNER)
            else TaskKeepaliveController.acquire(context, OWNER, cpu = false, network = true)
        },
        { proxy, timeoutMs -> measureXrayLatency(proxy, timeoutMs) },
        { ids -> probeXrayNodes(context, ids) }
    ) {
        scope.launch {
            TaskKeepaliveController.states.collect { snapshot -> setSuspended(snapshot.suspended) }
        }
    }

    private val mutex = Mutex()
    @Volatile private var suspended = false
    @Volatile private var batchJob: Job? = null
    private var active: LoopbackProxy? = null
    private var cleanupPending = false
    private val status = MutableStateFlow(XrayState())
    val state = status.asStateFlow()

    init {
        submit {
            if (store.exists()) {
                try {
                    showNodes(store.read())
                } catch (_: Exception) {
                    status.value = status.value.copy(unreadable = true, error = XrayError.STORAGE)
                }
            }
        }
    }

    private fun showNodes(list: XrayNodes, replacedId: String? = null) {
        val hasDuplicates = list.nodes.distinctBy { it.parsed.displayName }.size != list.nodes.size
        val options = list.nodes.mapIndexed { index, entry ->
            val name = entry.parsed.displayName
            val label = if (hasDuplicates) "${index + 1} · $name" else name
            XrayNodeOption(entry.id, name, label)
        }
        val ids = options.mapTo(mutableSetOf()) { it.id }
        status.value = status.value.copy(
            nodes = options, selectedId = list.selectedId, unreadable = false,
            latencies = status.value.latencies.filterKeys { it != replacedId && it in ids }
        )
    }

    private fun parseNode(id: String, link: String, line: Int? = null): StoredXrayNode? {
        if (link.length > XrayNode.MAX_LINK_CHARS) {
            fail(XrayError.LIMIT, line)
            return null
        }
        return try {
            StoredXrayNode(id, link)
        } catch (_: UnsupportedOperationException) {
            fail(XrayError.UNSUPPORTED, line)
            null
        } catch (_: IllegalArgumentException) {
            fail(XrayError.INVALID_LINK, line)
            null
        }
    }

    fun add(links: String) = submit {
        if (status.value.unreadable) return@submit fail(XrayError.STORAGE)
        if (links.length > XrayNodeStore.MAX_IMPORT_CHARS) return@submit fail(XrayError.LIMIT)
        val current = if (status.value.saved || store.exists()) store.read() else null
        val nodes = current?.nodes.orEmpty().toMutableList()
        val known = nodes.mapTo(mutableSetOf()) { it.parsed.outbound() }
        var skipped = 0
        for ((index, raw) in links.lineSequence().withIndex()) {
            val link = raw.trim()
            if (link.isEmpty()) continue
            val node = parseNode(UUID.randomUUID().toString(), link, index + 1) ?: return@submit
            if (!known.add(node.parsed.outbound())) {
                skipped++
                continue
            }
            if (nodes.size == XrayNodeStore.MAX_NODES) return@submit fail(XrayError.LIMIT, index + 1)
            nodes += node
        }
        val added = nodes.size - current?.nodes.orEmpty().size
        if (added == 0 && skipped == 0) return@submit fail(XrayError.INVALID_LINK)
        if (added > 0) {
            val next = XrayNodes(nodes, current?.selectedId ?: nodes.first().id)
            store.save(next)
            showNodes(next)
        }
        status.value = status.value.copy(imported = added, skipped = skipped)
    }

    fun replace(id: String, link: String) = submit {
        if (active != null || id != status.value.selectedId) return@submit
        val current = store.read()
        if (id != current.selectedId) return@submit
        val node = parseNode(id, link.trim()) ?: return@submit
        if (current.nodes.any { it.id != id && it.parsed.outbound() == node.parsed.outbound() }) {
            return@submit fail(XrayError.DUPLICATE)
        }
        val next = current.copy(nodes = current.nodes.map { if (it.id == id) node else it })
        store.save(next)
        showNodes(next, replacedId = id)
    }

    fun delete(id: String?) = submit {
        if (active != null || id != status.value.selectedId) return@submit
        if (id == null) {
            if (!status.value.unreadable) return@submit
        } else {
            val current = store.read()
            if (id != current.selectedId) return@submit
            val remaining = current.nodes.filterNot { it.id == id }
            if (remaining.isNotEmpty()) {
                val next = XrayNodes(remaining, remaining.first().id)
                store.save(next)
                return@submit showNodes(next)
            }
        }
        store.delete()
        status.value = XrayState(busy = true)
    }

    fun select(id: String) = submit {
        if (id == status.value.selectedId || status.value.nodes.none { it.id == id }) return@submit
        val current = store.read()
        val next = current.copy(selectedId = id)
        if (active == null) {
            store.save(next)
            showNodes(next)
        } else {
            switchLocked(current, next)
        }
    }

    fun start() = submit {
        if (active != null || !status.value.saved) return@submit
        if (status.value.unreadable) return@submit fail(XrayError.STORAGE)
        val nodes = store.read()
        val proxy = startCore(nodes.selected.parsed) ?: return@submit
        if (!activate(proxy, nodes)) stopLocked()
    }

    fun stop() = submit {
        if (active != null) stopLocked() else if (cleanupPending) closeCore()
    }

    internal suspend fun setSuspended(value: Boolean) {
        suspended = value
        if (!value) return
        batchJob?.cancel()
        mutex.withLock {
            if (active != null) stopLocked() else if (cleanupPending) closeCore()
        }
    }

    fun testAll() = submit(testingAll = true) {
        val ids = status.value.nodes.map { it.id }
        if (status.value.unreadable) return@submit fail(XrayError.STORAGE)
        if (ids.isEmpty()) return@submit
        if (cleanupPending) return@submit fail(XrayError.STOP)
        batchJob = currentCoroutineContext()[Job]
        try {
            // 暂停可能发生在 submit 拿锁后、IO 协程开始前；登记任务后再检查，避免漏掉取消。
            if (suspended) return@submit
            currentCoroutineContext().ensureActive()
            measureAll(ids).collect { delays ->
                currentCoroutineContext().ensureActive()
                val results = status.value.latencies.toMutableMap()
                val offset = results.size
                delays.forEachIndexed { index, ms ->
                    results[ids[offset + index]] = when (ms) {
                        XrayCore.TIMED_OUT -> XrayLatency.Timeout
                        in 0..XrayCore.BATCH_TIMEOUT_SECONDS * 1000 -> XrayLatency.Measured(ms.toLong())
                        else -> XrayLatency.Failed
                    }
                }
                status.value = status.value.copy(latencies = results)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            val results = status.value.latencies
            status.value = status.value.copy(latencies = ids.associateWith { results[it] ?: XrayLatency.Failed })
        } finally {
            batchJob = null
        }
    }

    fun testLatency() = submit(testing = true) {
        if (!status.value.saved) return@submit
        if (status.value.unreadable) return@submit fail(XrayError.STORAGE)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val running = active
        val proxy = running ?: startCore(store.read().selected.parsed, deadline) ?: return@submit
        try {
            val latency = probe(proxy, deadline)
            status.value = status.value.copy(latencyMs = latency)
        } catch (e: CancellationException) {
            throw e
        } catch (_: InterruptedIOException) {
            fail(XrayError.TIMEOUT)
        } catch (_: SSLException) {
            fail(XrayError.TLS)
        } catch (_: ProtocolException) {
            fail(XrayError.RESPONSE)
        } catch (_: Exception) {
            fail(XrayError.PROBE)
        } finally {
            // 单次测速不发布路由，也不能停掉本来就在工作的实例。
            if (running == null) closeCore()
        }
    }

    private suspend fun probe(proxy: LoopbackProxy, deadline: Long): Long {
        var retries = 0
        while (true) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) throw SocketTimeoutException()
            try {
                currentCoroutineContext().ensureActive()
                val latency = measure(proxy, remaining)
                currentCoroutineContext().ensureActive()
                if (deadline - System.nanoTime() <= 0) throw SocketTimeoutException()
                return latency
            } catch (e: IOException) {
                if (retries == 2 || !e.isTransientProbeFailure()) throw e
                val pause = 200L shl retries++
                if (deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(pause)) throw e
                delay(pause)
            }
        }
    }

    private fun IOException.isTransientProbeFailure(): Boolean {
        val causes = generateSequence<Throwable>(this) { it.cause }.take(6)
        val permanent = causes.any {
            it is InterruptedIOException || it is ProtocolException ||
                it is CertificateException || it is SSLPeerUnverifiedException
        }
        return !permanent && causes.any {
            it is ConnectException || it is IOException && it.isConnectionReset() ||
                it is SocketException && it.message.equals("SOCKS: Connection refused", ignoreCase = true)
        }
    }

    private fun activate(proxy: LoopbackProxy, nodes: XrayNodes, persist: Boolean = false): Boolean {
        try {
            // 先同步临时密文，发布成功才原子替换。两者都成功后再更新界面。
            if (persist) store.save(nodes) { publish(proxy) } else publish(proxy)
        } catch (_: Exception) {
            fail(XrayError.START)
            return false
        }
        active = proxy
        status.value = status.value.copy(
            selectedId = nodes.selectedId, running = true, httpPort = proxy.httpPort, socksPort = proxy.socksPort,
            error = null
        )
        return true
    }

    private suspend fun switchLocked(previous: XrayNodes, next: XrayNodes) {
        val old = checkNotNull(active)
        status.value = status.value.copy(switching = true, httpPort = null, socksPort = null)
        // 内核只有一个实例。换线间隙保留原路由占位，不能发布 null 让新请求静默直连。
        active = null
        try {
            if (!closeCore()) {
                when (coreRunning()) {
                    null -> return
                    false -> cleanupPending = false
                    true -> {
                        try {
                            old.awaitReady(System.nanoTime() + TimeUnit.SECONDS.toNanos(2))
                        } catch (_: IOException) {
                            return
                        }
                        cleanupPending = false
                        active = old
                        status.value = status.value.copy(httpPort = old.httpPort, socksPort = old.socksPort)
                        return
                    }
                }
            }
            val candidate = startCore(next.selected.parsed)
            if (candidate != null) {
                if (activate(candidate, next, persist = true)) return
                if (!closeCore()) return
            } else if (cleanupPending || status.value.error == XrayError.CORE) {
                return
            }
            currentCoroutineContext().ensureActive()
            val restored = startCore(previous.selected.parsed) ?: return
            if (activate(restored, previous)) fail(XrayError.SWITCH_RESTORED) else closeCore()
        } finally {
            if (active == null) {
                clearRoute()
                fail(XrayError.SWITCH_FAILED)
            }
        }
    }

    private fun coreRunning(): Boolean? = try {
        core.running()
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

    private suspend fun startCore(node: XrayNode, deadline: Long? = null): LoopbackProxy? {
        if (cleanupPending) {
            if (coreRunning() == false) cleanupPending = false else if (!closeCore()) return null
        }
        return try {
            val proxy = LoopbackProxy.allocate()
            core.start(node, proxy)
            val readyBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            proxy.awaitReady(if (deadline == null) readyBy else minOf(readyBy, deadline))
            currentCoroutineContext().ensureActive()
            proxy
        } catch (e: CancellationException) {
            closeCore()
            throw e
        } catch (_: SocketTimeoutException) {
            fail(XrayError.LISTENER)
            closeCore()
            null
        } catch (_: LinkageError) {
            fail(XrayError.CORE)
            null
        } catch (_: Exception) {
            fail(XrayError.START)
            closeCore()
            null
        }
    }

    private fun stopLocked() {
        clearRoute()
        closeCore()
    }

    private fun clearRoute() {
        active = null
        try {
            publish(null)
        } catch (_: Exception) {
            fail(XrayError.STOP)
        } finally {
            status.value = status.value.copy(running = false, httpPort = null, socksPort = null, latencyMs = null)
        }
    }

    private fun closeCore(): Boolean {
        cleanupPending = true
        try {
            core.stop()
            cleanupPending = false
        } catch (_: LinkageError) {
            fail(XrayError.CORE)
        } catch (_: Exception) {
            fail(XrayError.STOP)
        }
        return !cleanupPending
    }

    private fun fail(error: XrayError, line: Int? = null) {
        status.value = status.value.copy(error = error, errorLine = line, latencyMs = null)
    }

    private fun submit(testing: Boolean = false, testingAll: Boolean = false, action: suspend () -> Unit) {
        if (!mutex.tryLock()) return
        status.value = status.value.copy(
            busy = true, testing = testing || testingAll, testingAll = testingAll, error = null, errorLine = null,
            latencies = if (testingAll) emptyMap() else status.value.latencies,
            latencyMs = if (testingAll) status.value.latencyMs else null, imported = null, skipped = 0
        )
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(XrayError.STORAGE)
            }
        }.invokeOnCompletion {
            status.value = status.value.copy(busy = false, testing = false, testingAll = false, switching = false)
            mutex.unlock()
        }
    }

    private companion object {
        const val OWNER = "embedded-xray"
    }
}
