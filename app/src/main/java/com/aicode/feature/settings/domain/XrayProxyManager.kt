package com.aicode.feature.settings.domain

import android.content.Context
import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.remote.measureXrayLatency
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.domain.model.XrayNode
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.InterruptedIOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

internal enum class XrayError { INVALID_LINK, UNSUPPORTED, STORAGE, CORE, START, STOP, TIMEOUT, PROBE }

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
    private val measure: (LoopbackProxy) -> Long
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
        ::measureXrayLatency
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
        val running = active
        val proxy = running ?: startCore() ?: return@submit
        try {
            status.value = status.value.copy(latencyMs = measure(proxy))
        } catch (e: CancellationException) {
            throw e
        } catch (_: InterruptedIOException) {
            fail(XrayError.TIMEOUT)
        } catch (_: Exception) {
            fail(XrayError.PROBE)
        } finally {
            // 单次测速不发布路由，也不能停掉本来就在工作的实例。
            if (running == null) closeCore()
        }
    }

    private fun startCore(): LoopbackProxy? {
        val node = store.read()
        return try {
            LoopbackProxy.allocate().also { core.start(node, it) }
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

    private fun submit(testing: Boolean = false, action: () -> Unit) {
        if (!mutex.tryLock()) return
        status.value = status.value.copy(busy = true, testing = testing, error = null, latencyMs = null)
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(XrayError.STORAGE)
            } finally {
                status.value = status.value.copy(busy = false, testing = false)
                mutex.unlock()
            }
        }
    }

    private companion object {
        const val OWNER = "embedded-xray"
    }
}
