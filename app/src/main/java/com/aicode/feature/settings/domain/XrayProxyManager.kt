package com.aicode.feature.settings.domain

import android.content.Context
import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.core.net.isConnectionReset
import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.remote.measureXrayLatency
import com.aicode.feature.settings.data.repository.XrayNodeStore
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
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

internal enum class XrayError { INVALID_LINK, UNSUPPORTED, STORAGE, CORE, START, STOP, LISTENER, TIMEOUT, TLS, RESPONSE, PROBE }

internal data class XrayState(
    val name: String? = null,
    val saved: Boolean = false,
    val running: Boolean = false,
    val busy: Boolean = false,
    val testing: Boolean = false,
    val httpPort: Int? = null,
    val socksPort: Int? = null,
    val latencyMs: Long? = null,
    val error: XrayError? = null
)

@Singleton
internal class XrayProxyManager(
    private val store: XrayNodeStore,
    private val core: XrayCore,
    private val scope: CoroutineScope,
    private val publish: (LoopbackProxy?) -> Unit,
    private val measure: suspend (LoopbackProxy, Long) -> Long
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
        { proxy, timeoutMs -> measureXrayLatency(proxy, timeoutMs) }
    ) {
        scope.launch {
            TaskKeepaliveController.states.collect { snapshot ->
                if (snapshot.suspended) mutex.withLock {
                    if (active != null) stopLocked()
                }
            }
        }
    }

    private val mutex = Mutex()
    private var active: LoopbackProxy? = null
    private val status = MutableStateFlow(XrayState())
    val state = status.asStateFlow()

    init {
        submit {
            if (store.exists()) {
                status.value = status.value.copy(saved = true)
                status.value = status.value.copy(name = store.read().displayName)
            }
        }
    }

    fun save(link: String) = submit {
        if (active != null) return@submit
        val node = try {
            XrayNode.parse(link)
        } catch (_: UnsupportedOperationException) {
            return@submit fail(XrayError.UNSUPPORTED)
        } catch (_: IllegalArgumentException) {
            return@submit fail(XrayError.INVALID_LINK)
        }
        store.save(link)
        status.value = XrayState(name = node.displayName, saved = true, busy = true)
    }

    fun delete() = submit {
        if (active != null) return@submit
        store.delete()
        status.value = XrayState(busy = true)
    }

    fun start() = submit {
        if (active != null || !status.value.saved) return@submit
        val proxy = startCore() ?: return@submit
        active = proxy
        try {
            publish(proxy)
            status.value = status.value.copy(running = true, httpPort = proxy.httpPort, socksPort = proxy.socksPort)
        } catch (_: Exception) {
            fail(XrayError.START)
            stopLocked()
        }
    }

    fun stop() = submit {
        if (active != null) stopLocked()
    }

    fun testLatency() = submit(testing = true) {
        if (!status.value.saved) return@submit
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val running = active
        val proxy = running ?: startCore(deadline) ?: return@submit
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

    private suspend fun startCore(deadline: Long? = null): LoopbackProxy? {
        val node = store.read()
        return try {
            val proxy = LoopbackProxy.allocate()
            core.start(node, proxy)
            val readyBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            proxy.awaitReady(if (deadline == null) readyBy else minOf(readyBy, deadline))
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
        active = null
        try {
            publish(null)
        } catch (_: Exception) {
            fail(XrayError.STOP)
        } finally {
            status.value = status.value.copy(running = false, httpPort = null, socksPort = null, latencyMs = null)
            closeCore()
        }
    }

    private fun closeCore() {
        try {
            core.stop()
        } catch (_: LinkageError) {
            fail(XrayError.CORE)
        } catch (_: Exception) {
            fail(XrayError.STOP)
        }
    }

    private fun fail(error: XrayError) {
        status.value = status.value.copy(error = error, latencyMs = null)
    }

    private fun submit(testing: Boolean = false, action: suspend () -> Unit) {
        if (!mutex.tryLock()) return
        status.value = status.value.copy(busy = true, testing = testing, error = null, latencyMs = null)
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(XrayError.STORAGE)
            }
        }.invokeOnCompletion {
            status.value = status.value.copy(busy = false, testing = false)
            mutex.unlock()
        }
    }

    private companion object {
        const val OWNER = "embedded-xray"
    }
}
