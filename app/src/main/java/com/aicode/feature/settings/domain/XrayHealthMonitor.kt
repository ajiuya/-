package com.aicode.feature.settings.domain

import com.aicode.core.net.NetworkStatus
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal class XrayHealthMonitor(private val network: StateFlow<NetworkStatus.Snapshot>) {
    internal data class Link(val online: Boolean, val generation: Long, val recovery: Long)
    internal enum class Trigger { START, NETWORK, RETRY, TICK }

    private fun link(value: NetworkStatus.Snapshot) = Link(
        value.isOnline && value.blocked != true, value.networkGeneration, value.recoveryVersion
    )
    val current: Link get() = link(network.value)
    private val events = Channel<Trigger>(Channel.CONFLATED)
    @Volatile private var enabled = false
    private val retryRequested = AtomicBoolean()

    fun reset(running: Boolean, immediate: Boolean = false) {
        enabled = running
        retryRequested.set(immediate)
        events.trySend(if (immediate) Trigger.RETRY else Trigger.START)
    }

    fun retry() {
        if (enabled && retryRequested.compareAndSet(false, true)) events.trySend(Trigger.RETRY)
    }

    fun start(scope: CoroutineScope, mutex: Mutex, inspect: suspend (Link, Trigger) -> Long?) {
        var last = current
        scope.launch {
            network.map(::link).distinctUntilChanged().collect { now ->
                if (enabled && last != now) events.trySend(Trigger.NETWORK)
                last = now
            }
        }
        // 网络抖动只更新下一次检查，不能用 collectLatest 取消正在替换的唯一内核。
        scope.launch {
            var waitMs: Long? = null
            while (currentCoroutineContext().isActive) {
                var trigger = waitMs?.let { withTimeoutOrNull(it) { events.receive() } ?: Trigger.TICK }
                    ?: events.receive()
                while (enabled && trigger == Trigger.NETWORK && !retryRequested.get() && current.online) {
                    trigger = withTimeoutOrNull(1_200L) { events.receive() } ?: break
                }
                // 等待用户操作期间可能换网。拿到内核锁再取快照，并只消费一次手动重试。
                waitMs = mutex.withLock {
                    when {
                        !enabled -> null
                        retryRequested.getAndSet(false) -> inspect(current, Trigger.RETRY)
                        trigger == Trigger.RETRY -> waitMs
                        trigger == Trigger.START && current.online -> LOCAL_INTERVAL
                        else -> inspect(current, trigger)
                    }
                }
            }
        }
    }

    companion object {
        const val LOCAL_INTERVAL = 30_000L
    }
}
