package com.aicode.feature.settings.domain

import android.content.Context
import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.core.net.NetworkStatus
import com.aicode.core.net.ModelTraffic
import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.core.net.isConnectionReset
import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.remote.XrayProbe
import com.aicode.feature.settings.data.remote.measureXrayLatency
import com.aicode.feature.settings.data.remote.probeXrayNodes
import com.aicode.feature.settings.data.repository.StoredXrayNode
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.data.repository.XrayNodes
import com.aicode.feature.settings.data.repository.XrayRuntimeSettings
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
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.supervisorScope
import okhttp3.OkHttpClient

internal enum class XrayHealth { NORMAL, OFFLINE, CHECKING, DEGRADED, RECOVERING, FAILED }

internal enum class XrayError {
    INVALID_LINK, UNSUPPORTED_PROTOCOL, UNSUPPORTED_TRANSPORT, UNSUPPORTED_SECURITY, UNSUPPORTED,
    LIMIT, DUPLICATE, STORAGE, CORE, START, STOP, SWITCH_RESTORED,
    SWITCH_FAILED, LISTENER, TIMEOUT, TLS, RESPONSE, PROBE
}

internal sealed interface XrayLatency {
    data class Measured(val ms: Long) : XrayLatency
    data object Timeout : XrayLatency
    data object BadResponse : XrayLatency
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
    val skipped: Int = 0,
    val health: XrayHealth = XrayHealth.NORMAL,
    val enhancedKeepalive: Boolean = false,
    val routeChecks: Boolean = false,
    val backupId: String? = null,
    val restoreOnOpen: Boolean = false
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
    private val measure: suspend (LoopbackProxy, Long, XrayProbe) -> Long,
    private val measureAll: (List<String>) -> Flow<IntArray>,
    private val network: StateFlow<NetworkStatus.Snapshot>? = null,
    private val protect: (Boolean?) -> Unit = {},
    private val probeBackup: suspend (String) -> Boolean = { false },
    private val settings: XrayRuntimeSettings? = null,
    private val blockRoute: () -> Unit = {},
    private val traffic: ModelTraffic = ModelTraffic(),
    private val failureSettings: Flow<com.aicode.feature.settings.data.repository.StreamRecoverySettings>? = null
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        store: XrayNodeStore,
        client: OkHttpClient,
        generalSettings: GeneralSettingsRepository
    ) : this(
        store, XrayCore(), CoroutineScope(SupervisorJob() + Dispatchers.IO),
        { proxy ->
            AppProxy.embedded = proxy
            client.connectionPool.evictAll()
        },
        { proxy, timeoutMs, target -> measureXrayLatency(proxy, timeoutMs, target) },
        { ids -> probeXrayNodes(context, ids) },
        network = NetworkStatus.states,
        protect = { enhanced ->
            if (enhanced == null) TaskKeepaliveController.release(context, OWNER)
            else TaskKeepaliveController.acquire(context, OWNER, cpu = enhanced, network = true)
        },
        probeBackup = { id ->
            probeXrayNodes(context, listOf(id), XrayProbe.ROUTE).single().single() in 0..XrayCore.BATCH_TIMEOUT_SECONDS * 1000
        },
        settings = XrayRuntimeSettings(context),
        traffic = AppProxy.modelTraffic,
        failureSettings = generalSettings.streamRecoveryFlow,
        blockRoute = {
            AppProxy.embedded = LoopbackProxy.unavailable
            client.connectionPool.evictAll()
        }
    ) {
        scope.launch {
            TaskKeepaliveController.states.collect { snapshot -> setSuspended(snapshot.suspended) }
        }
    }

    private val mutex = Mutex()
    private val userAction = Mutex()
    @Volatile private var healthProbe: Job? = null
    @Volatile private var checkModelFailures = failureSettings == null
    @Volatile private var modelInspection = false
    private val stopRequested = AtomicBoolean()
    private val disableChecksRequested = AtomicBoolean()
    private val stopping get() = suspended || stopRequested.get()
    private val actionPending get() = stopping || disableChecksRequested.get() || userAction.isLocked
    private var firstOpen = true
    private var localFailures = 0
    private var recoveryAttempts = 0
    private var stableChecks = 0
    private var routeFailures = 0
    private var routeTicks = 0
    private var lastLink: XrayHealthMonitor.Link? = null
    private val monitor = network?.let { XrayHealthMonitor(it) }
    @Volatile private var suspended = false
    @Volatile private var batchJob: Job? = null
    private var active: LoopbackProxy? = null
    private var cleanupPending = false
    private val status = MutableStateFlow(XrayState())
    val state = status.asStateFlow()

    init {
        submit {
            if (settings != null) status.value = status.value.copy(
                enhancedKeepalive = settings.enhancedKeepalive,
                routeChecks = settings.routeChecks,
                restoreOnOpen = settings.restoreOnOpen
            )
            if (store.exists()) {
                try {
                    showNodes(store.read())
                } catch (_: Exception) {
                    status.value = status.value.copy(unreadable = true, error = XrayError.STORAGE)
                }
            }
        }
        if (failureSettings != null) scope.launch {
            failureSettings.collect {
                checkModelFailures = it.checkProxy
                if (!it.checkProxy && modelInspection) healthProbe?.cancel()
            }
        }
        monitor?.start(scope, mutex, ::inspectHealth)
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
            nodes = options, selectedId = list.selectedId, backupId = list.backupId, unreadable = false,
            latencyMs = status.value.latencyMs?.takeIf { status.value.selectedId == list.selectedId },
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
        } catch (error: UnsupportedOperationException) {
            fail(when (error) {
                is XrayNode.UnsupportedProtocol -> XrayError.UNSUPPORTED_PROTOCOL
                is XrayNode.UnsupportedTransport -> XrayError.UNSUPPORTED_TRANSPORT
                is XrayNode.UnsupportedSecurity -> XrayError.UNSUPPORTED_SECURITY
                else -> XrayError.UNSUPPORTED
            }, line)
            null
        } catch (_: IllegalArgumentException) {
            fail(XrayError.INVALID_LINK, line)
            null
        }
    }

    fun setEnhancedKeepalive(enabled: Boolean) = submit {
        settings?.setEnhanced(enabled)
        status.value = status.value.copy(enhancedKeepalive = enabled)
        if (active != null && status.value.health != XrayHealth.FAILED) protect(enabled)
    }

    fun setRouteChecks(enabled: Boolean) = submit(priority = if (enabled) null else disableChecksRequested) {
        settings?.setChecks(enabled)
        status.value = status.value.copy(routeChecks = enabled)
        routeFailures = 0
        routeTicks = 0
        if (!enabled && status.value.health == XrayHealth.DEGRADED && localFailures == 0) {
            status.value = status.value.copy(health = XrayHealth.NORMAL)
        }
    }

    fun setBackup(id: String?) = submit {
        if (!status.value.saved || status.value.unreadable) return@submit
        val previous = store.read()
        if (id != null && (!status.value.routeChecks || id == previous.selectedId || previous.nodes.none { it.id == id })) {
            return@submit
        }
        val next = previous.copy(backupId = id)
        store.save(next)
        routeFailures = 0
        showNodes(next)
    }

    fun setRestoreOnOpen(enabled: Boolean) = submit {
        check(settings?.remember(status.value.running, enabled) != false)
        status.value = status.value.copy(restoreOnOpen = enabled)
    }

    fun onAppVisible() {
        scope.launch {
            mutex.withLock {
                if (!firstOpen) return@withLock
                if (suspended) return@withLock
                firstOpen = false
                if (settings?.pending != true || active != null) return@withLock
                if (settings.userStopped()) return@withLock clearRoute()
                active = LoopbackProxy.unavailable
                status.value = status.value.copy(running = true, health = XrayHealth.RECOVERING)
                monitor?.reset(true, immediate = true)
            }
        }
    }

    fun retry() {
        val snapshot = state.value
        when {
            !snapshot.running -> start()
            snapshot.health == XrayHealth.DEGRADED && !snapshot.routeChecks -> testLatency()
            else -> monitor?.retry()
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
            val next = current?.copy(nodes = nodes) ?: XrayNodes(nodes, nodes.first().id)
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

    fun delete(id: String?) = submit(keepLatency = true) {
        val snapshot = status.value
        if (id == null) {
            if (!snapshot.unreadable || active != null) return@submit
        } else {
            if (snapshot.unreadable || snapshot.nodes.none { it.id == id }) return@submit
            if (id == snapshot.selectedId && (active != null || snapshot.running)) return@submit
            val current = store.read()
            if (current.selectedId != snapshot.selectedId || current.nodes.none { it.id == id }) return@submit
            val remaining = current.nodes.filterNot { it.id == id }
            if (remaining.isNotEmpty()) {
                val selected = if (current.selectedId == id) remaining.first().id else current.selectedId
                val next = current.copy(
                    nodes = remaining,
                    selectedId = selected,
                    backupId = current.backupId?.takeUnless { it == id || it == selected }
                )
                store.save(next)
                if (next.backupId != current.backupId) routeFailures = 0
                return@submit showNodes(next)
            }
        }
        store.delete()
        status.value = XrayState(
            busy = true, enhancedKeepalive = status.value.enhancedKeepalive,
            routeChecks = status.value.routeChecks, restoreOnOpen = status.value.restoreOnOpen
        )
    }

    fun select(id: String) = submit {
        if (id == status.value.selectedId || status.value.nodes.none { it.id == id }) return@submit
        val current = store.read()
        val next = current.copy(selectedId = id, backupId = current.backupId?.takeUnless { it == id })
        if (active == null) {
            store.save(next)
            showNodes(next)
        } else {
            switchLocked(current, next)
        }
    }

    fun start() = submit {
        if (suspended || active != null || !status.value.saved) return@submit
        if (status.value.unreadable) return@submit fail(XrayError.STORAGE)
        val nodes = store.read()
        val proxy = startCore(nodes.selected.parsed) ?: return@submit
        if (suspended || !activate(proxy, nodes)) stopLocked()
    }

    fun stop() = submit(priority = stopRequested) {
        if (active != null) stopLocked() else if (cleanupPending) closeCore()
    }

    internal suspend fun setSuspended(value: Boolean) {
        suspended = value
        if (!value) return
        batchJob?.cancel()
        healthProbe?.cancel()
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
                        XrayCore.BAD_RESPONSE -> XrayLatency.BadResponse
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
        if (running === LoopbackProxy.unavailable) return@submit fail(XrayError.START)
        val proxy = running ?: startCore(store.read().selected.parsed, deadline) ?: return@submit
        val link = monitor?.current
        try {
            val latency = probe(proxy, deadline)
            if (stopping || monitor?.current != link) return@submit
            status.value = status.value.copy(latencyMs = latency)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (stopping || monitor?.current != link) return@submit
            fail(when (e) {
                is InterruptedIOException -> XrayError.TIMEOUT
                is SSLException -> XrayError.TLS
                is ProtocolException -> XrayError.RESPONSE
                else -> XrayError.PROBE
            })
        } finally {
            // 单次测速不发布路由，也不能停掉本来就在工作的实例。
            if (running == null) closeCore()
        }
        // 明文测速不能清除 HTTPS 线路故障，也不能推迟下一次自动检测。
        if (running != null && !status.value.routeChecks && status.value.health != XrayHealth.OFFLINE) {
            if (status.value.error == null) {
                routeFailures = 0
                routeTicks = 0
                status.value = status.value.copy(health = XrayHealth.NORMAL)
            } else status.value = status.value.copy(health = XrayHealth.DEGRADED)
        }
    }

    private suspend fun probe(proxy: LoopbackProxy, deadline: Long): Long {
        var retries = 0
        while (true) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) throw SocketTimeoutException()
            try {
                currentCoroutineContext().ensureActive()
                val latency = measure(proxy, remaining, XrayProbe.LATENCY)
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

    private suspend fun inspectHealth(link: XrayHealthMonitor.Link, trigger: XrayHealthMonitor.Trigger): Long? {
        val start = System.nanoTime()
        modelInspection = trigger == XrayHealthMonitor.Trigger.MODEL_FAILURE
        return try {
            if (modelInspection && (!checkModelFailures || active === LoopbackProxy.unavailable)) {
                return XrayHealthMonitor.LOCAL_INTERVAL
            }
            checkHealth(link, trigger)
        } finally {
            modelInspection = false
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            FileLogger.i("XrayHealth", "trigger=$trigger health=${status.value.health} localFailures=$localFailures " +
                "routeFailures=$routeFailures restarts=$recoveryAttempts elapsedMs=$elapsed")
        }
    }

    private suspend fun checkHealth(link: XrayHealthMonitor.Link, trigger: XrayHealthMonitor.Trigger): Long? {
        val proxy = active ?: return null
        val interval = XrayHealthMonitor.LOCAL_INTERVAL
        if (stopping) return null
        val retry = trigger == XrayHealthMonitor.Trigger.RETRY
        if (actionPending && !retry) return interval
        if (status.value.health == XrayHealth.FAILED && !retry) return null
        if (retry && proxy === LoopbackProxy.unavailable) {
            recoveryAttempts = 0
            protect(status.value.enhancedKeepalive)
        }
        if (link != lastLink) {
            routeFailures = 0
            lastLink = link
        }
        if (!link.online) {
            status.value = status.value.copy(health = XrayHealth.OFFLINE)
            return null
        }
        if (proxy === LoopbackProxy.unavailable) return recoverLocked()
        val localReady = coreRunning() == true && try {
            proxy.awaitReady(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(800))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (outdated(link)) return interval
        if (!localReady) {
            stableChecks = 0
            if (++localFailures < 2) {
                status.value = status.value.copy(health = XrayHealth.CHECKING)
                return 2_000L
            }
            if (!traffic.reserveChange(proxy)) {
                status.value = status.value.copy(health = XrayHealth.CHECKING)
                return 5_000L
            }
            blockRoute()
            traffic.watch(null)
            active = LoopbackProxy.unavailable
            return recoverLocked()
        }
        localFailures = 0
        // 刚发布就反复退出的内核同样受重启预算约束。
        if (trigger == XrayHealthMonitor.Trigger.TICK && stableChecks < 4 && ++stableChecks == 4) recoveryAttempts = 0
        val checkRoute = status.value.routeChecks && (modelInspection || retry || trigger == XrayHealthMonitor.Trigger.NETWORK ||
            routeFailures in 1..2 || ++routeTicks >= 4)
        if (!checkRoute) {
            if (status.value.health in listOf(XrayHealth.CHECKING, XrayHealth.OFFLINE)) {
                status.value = status.value.copy(health = if (routeFailures == 0) XrayHealth.NORMAL else XrayHealth.DEGRADED)
            }
            return interval
        }
        routeTicks = 0
        val previousHealth = status.value.health
        status.value = status.value.copy(health = XrayHealth.CHECKING)
        try {
            val reached = runProbe { measure(proxy, 6_000L, XrayProbe.ROUTE) >= 0 } ?: return interval
            if (outdated(link)) return interval
            if (reached) {
                routeFailures = 0
                status.value = status.value.copy(health = XrayHealth.NORMAL)
                return interval
            }
            status.value = status.value.copy(health = XrayHealth.DEGRADED)
            if (++routeFailures < 3) return 15_000L
            val backup = status.value.backupId ?: return interval
            val backupReady = runProbe { probeBackup(backup) } ?: return interval
            FileLogger.i("XrayHealth", "backupReady=$backupReady")
            if (!backupReady || outdated(link)) return interval
            val saved = try { store.read() } catch (_: Exception) {
                fail(XrayError.STORAGE)
                return interval
            }
            if (saved.backupId != backup || saved.selectedId != status.value.selectedId || outdated(link)) return interval
            if (!traffic.reserveChange(proxy)) {
                FileLogger.i("XrayHealth", "switch=deferred reason=active")
                routeFailures = 2
                return 15_000L
            }
            try {
                if (outdated(link)) return interval
                switchLocked(saved, saved.copy(selectedId = backup, backupId = null), verifiedOn = link)
                FileLogger.i("XrayHealth", "switched=${status.value.selectedId == backup} health=${status.value.health}")
            } finally {
                traffic.endChange(proxy)
            }
            return interval
        } finally {
            if (status.value.health == XrayHealth.CHECKING) status.value = status.value.copy(health = previousHealth)
        }
    }

    private fun outdated(link: XrayHealthMonitor.Link) =
        actionPending || monitor?.current != link || modelInspection && !checkModelFailures

    // 只允许取消外部检测。内核启停与持久化在同一把锁下串行收尾。
    private suspend fun runProbe(check: suspend () -> Boolean): Boolean? = supervisorScope {
        val request = async(start = CoroutineStart.LAZY) { check() }
        healthProbe = request
        try {
            if (actionPending || modelInspection && !checkModelFailures) request.cancel()
            request.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: Exception) {
            false
        } finally {
            healthProbe = null
        }
    }

    private suspend fun recoverLocked(): Long? {
        status.value = status.value.copy(health = XrayHealth.RECOVERING, httpPort = null, socksPort = null, latencyMs = null)
        if (recoveryAttempts >= MAX_RESTARTS) return exhausted()
        recoveryAttempts++
        val nodes = try { store.read() } catch (_: Exception) {
            fail(XrayError.STORAGE)
            return exhausted()
        }
        if (status.value.unreadable || !status.value.saved) showNodes(nodes)
        if (coreRunning() == false || closeCore()) {
            cleanupPending = false
            if (stopping) return null
            val candidate = startCore(nodes.selected.parsed)
            if (candidate != null) {
                if (!stopping && activate(candidate, nodes, repairing = true)) {
                    return XrayHealthMonitor.LOCAL_INTERVAL
                }
                closeCore()
                blockRoute()
            }
        }
        return when (recoveryAttempts) {
            1 -> 3_000L
            2 -> 10_000L
            else -> exhausted()
        }
    }

    private fun exhausted(): Long? {
        status.value = status.value.copy(health = XrayHealth.FAILED, httpPort = null, socksPort = null)
        protect(null)
        return null
    }

    private fun activate(
        proxy: LoopbackProxy, nodes: XrayNodes, persist: Boolean = false, repairing: Boolean = false,
        verifiedOn: XrayHealthMonitor.Link? = null
    ): Boolean {
        try {
            // 先同步临时密文，发布成功才原子替换。两者都成功后再更新界面。
            val publishRoute = {
                check(!stopping && (verifiedOn == null || !outdated(verifiedOn)))
                traffic.watch(proxy) { if (checkModelFailures) monitor?.modelFailure() }
                publish(proxy)
            }
            if (persist) store.save(nodes, publishRoute) else publishRoute()
        } catch (_: Exception) {
            fail(XrayError.START)
            return false
        }
        active = proxy
        if (!repairing) recoveryAttempts = 0
        localFailures = 0
        stableChecks = 0
        routeFailures = 0
        routeTicks = 0
        lastLink = monitor?.current
        protect(status.value.enhancedKeepalive)
        val remembered = settings?.remember(true) != false
        val previous = status.value
        status.value = previous.copy(
            selectedId = nodes.selectedId, backupId = nodes.backupId, running = true,
            latencyMs = previous.latencyMs.takeIf { previous.selectedId == nodes.selectedId },
            httpPort = proxy.httpPort, socksPort = proxy.socksPort,
            health = if (lastLink?.online == false) XrayHealth.OFFLINE else XrayHealth.NORMAL,
            error = if (remembered) null else XrayError.STORAGE
        )
        monitor?.reset(true)
        return true
    }

    private suspend fun switchLocked(previous: XrayNodes, next: XrayNodes, verifiedOn: XrayHealthMonitor.Link? = null) {
        val automatic = verifiedOn != null
        val old = checkNotNull(active)
        val guarded = automatic || old === LoopbackProxy.unavailable
        status.value = status.value.copy(
            switching = !automatic, httpPort = null, socksPort = null,
            health = if (automatic) XrayHealth.RECOVERING else status.value.health
        )
        // 内核只有一个实例。换线间隙保留原路由占位，不能发布 null 让新请求静默直连。
        active = null
        try {
            if (!closeCore()) {
                when (coreRunning()) {
                    null -> return
                    false -> cleanupPending = false
                    true -> {
                        if (old === LoopbackProxy.unavailable) return
                        try {
                            old.awaitReady(System.nanoTime() + TimeUnit.SECONDS.toNanos(2))
                        } catch (_: IOException) {
                            return
                        }
                        cleanupPending = false
                        active = old
                        status.value = status.value.copy(httpPort = old.httpPort, socksPort = old.socksPort,
                            health = if (automatic) XrayHealth.DEGRADED else status.value.health)
                        return
                    }
                }
            }
            if (stopping) return
            val candidate = startCore(next.selected.parsed)
            if (candidate != null) {
                if (!stopping && (verifiedOn == null || !outdated(verifiedOn)) &&
                    activate(candidate, next, persist = true, verifiedOn = verifiedOn)) return
                if (!closeCore()) return
            } else if (cleanupPending || status.value.error == XrayError.CORE) {
                return
            }
            currentCoroutineContext().ensureActive()
            if (stopping) return
            val restored = startCore(previous.selected.parsed) ?: return
            if (!stopping && activate(restored, previous)) fail(XrayError.SWITCH_RESTORED) else closeCore()
        } finally {
            if (active == null) {
                if (stopping) {
                    clearRoute()
                } else if (guarded) {
                    traffic.watch(null)
                    blockRoute()
                    active = LoopbackProxy.unavailable
                    exhausted()
                } else {
                    clearRoute()
                    fail(XrayError.SWITCH_FAILED)
                }
            } else if (automatic && status.value.selectedId == previous.selectedId) {
                status.value = status.value.copy(health = XrayHealth.DEGRADED)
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
        monitor?.reset(false)
        traffic.watch(null)
        active = null
        if (settings?.remember(false) == false) fail(XrayError.STORAGE)
        try {
            publish(null)
        } catch (_: Exception) {
            fail(XrayError.STOP)
        } finally {
            protect(null)
            status.value = status.value.copy(running = false, httpPort = null, socksPort = null, latencyMs = null,
                health = XrayHealth.NORMAL)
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

    private fun submit(
        testing: Boolean = false, testingAll: Boolean = false, priority: AtomicBoolean? = null,
        keepLatency: Boolean = testingAll,
        action: suspend () -> Unit
    ) {
        // 健康检查持锁时界面仍可操作。此时停止和关闭检测必须排队，已禁用的手动操作仍拒绝重入。
        if (priority != null && (status.value.busy || !priority.compareAndSet(false, true))) return
        var admitted = userAction.tryLock()
        if (!admitted && priority == null) return
        healthProbe?.cancel()
        var acquired = admitted && mutex.tryLock()
        fun markBusy() {
            status.value = status.value.copy(
                busy = true, testing = testing || testingAll, testingAll = testingAll, error = null, errorLine = null,
                latencies = if (testingAll) emptyMap() else status.value.latencies,
                latencyMs = if (keepLatency) status.value.latencyMs else null, imported = null, skipped = 0
            )
        }
        if (acquired) markBusy()
        scope.launch {
            try {
                if (!admitted) {
                    userAction.lock()
                    admitted = true
                }
                if (!acquired) {
                    mutex.lock()
                    acquired = true
                    markBusy()
                }
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(XrayError.STORAGE)
            }
        }.invokeOnCompletion {
            if (acquired) {
                status.value = status.value.copy(busy = false, testing = false, testingAll = false, switching = false)
                mutex.unlock()
            }
            priority?.set(false)
            if (admitted) userAction.unlock()
        }
    }

    private companion object {
        const val OWNER = "embedded-xray"
        const val MAX_RESTARTS = 3
    }
}
