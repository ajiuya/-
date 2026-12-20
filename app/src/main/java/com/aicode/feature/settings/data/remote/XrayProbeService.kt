package com.aicode.feature.settings.data.remote

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import com.aicode.AIEditorApp
import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.domain.model.XrayNode
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val TEST_NODES = 0
private const val VERIFY_BACKUP = 1
private const val NODE_IDS = "nodes"
private const val DELAYS = "delays"
private const val PROGRESS = -2

internal sealed interface XrayProbeUpdate {
    data class Progress(val index: Int, val delayMs: Int) : XrayProbeUpdate
    class Batch(val offset: Int, val delays: IntArray) : XrayProbeUpdate
}

// libXray 的 pingBatch 和 runXray 共享进程级状态，不能在代理所在进程探测。
internal class XrayProbeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    override fun onBind(intent: Intent): IBinder? {
        if ((application as? AIEditorApp)?.isXrayProbeProcess != true) return null
        AppProxy.installAuthenticator()
        return Messenger(Handler(Looper.getMainLooper()) { request ->
            val receiver = request.replyTo
            if (request.sendingUid != Process.myUid() || receiver == null) return@Handler true
            val ids = request.data.getStringArrayList(NODE_IDS)
            val target = when (request.what) {
                TEST_NODES -> XrayProbe.LATENCY
                VERIFY_BACKUP -> XrayProbe.ROUTE
                else -> null
            }
            if (target == null || ids == null || ids.size !in 1..XrayNodeStore.MAX_NODES || work?.isActive == true) {
                receiver.failProbe()
            } else {
                work = scope.launch { measure(ids, target, receiver) }
            }
            true
        }).binder
    }

    private suspend fun measure(ids: List<String>, target: XrayProbe, receiver: Messenger) {
        try {
            val saved = XrayNodeStore(this).read()
            val nodes = if (target == XrayProbe.ROUTE) {
                check(ids.single() == saved.backupId)
                listOf(saved.nodes.single { it.id == saved.backupId })
            } else {
                check(saved.nodes.map { it.id } == ids)
                saved.nodes
            }
            XrayCore().pingGroups(nodes.map { it.parsed }, target, onProgress = { position, ms ->
                receiver.send(Message.obtain().apply {
                    what = PROGRESS
                    arg1 = position
                    data.putIntArray(DELAYS, intArrayOf(ms))
                })
            }) { index, delays ->
                receiver.send(Message.obtain().apply {
                    what = index
                    data.putIntArray(DELAYS, delays)
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RemoteException) {
            return
        } catch (_: Exception) {
            receiver.failProbe()
        } catch (_: LinkageError) {
            receiver.failProbe()
        }
    }

    private fun Messenger.failProbe() {
        try {
            send(Message.obtain().apply { what = -1 })
        } catch (_: RemoteException) {
            return
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        work?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

// 解绑不能中断已进入的同步 JNI。新服务实例应在可取消的协程锁上等待，而不是在原生锁上排队。
private val probeLock = Mutex()
private var pendingStop: XrayCore? = null

internal suspend fun XrayCore.pingGroups(
    nodes: List<XrayNode>,
    target: XrayProbe,
    probe: suspend (LoopbackProxy) -> Long = ::probeLatency,
    onProgress: (Int, Int) -> Unit = { _, _ -> },
    deliver: (Int, IntArray) -> Unit
) {
    for ((index, group) in nodes.chunked(target.batchSize).withIndex()) {
        val delays = probeLock.withLock {
            currentCoroutineContext().ensureActive()
            pendingStop?.let { previous ->
                if (previous.running()) previous.stop()
                pendingStop = null
                currentCoroutineContext().ensureActive()
            }
            if (target == XrayProbe.ROUTE) {
                return@withLock try {
                    pingBatch(group)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    IntArray(group.size) { XrayCore.FAILED }
                }
            }
            val proxies = LoopbackProxy.allocateProbes(group.size)
            try {
                // 原生 pingBatch 不返回响应码，无法排除跳转和登录页。
                try {
                    startProbes(group, proxies)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withLock IntArray(group.size) { XrayCore.START_FAILED }
                }
                currentCoroutineContext().ensureActive()
                coroutineScope {
                    proxies.mapIndexed { position, proxy ->
                        async(Dispatchers.IO) {
                            val result = probeResult(proxy, probe)
                            currentCoroutineContext().ensureActive()
                            onProgress(index * target.batchSize + position, result)
                            result
                        }
                    }.awaitAll().toIntArray()
                }
            } finally {
                // 服务可以重建，原生内核仍属于进程。停核未确认时连备用验证也不能复用它。
                pendingStop = this@pingGroups
                stop()
                pendingStop = null
            }
        }
        currentCoroutineContext().ensureActive()
        deliver(index, delays)
    }
}

private class ListenerFailure : IOException()

private suspend fun probeResult(proxy: LoopbackProxy, probe: suspend (LoopbackProxy) -> Long): Int = try {
    val latency = probe(proxy)
    if (latency > XrayCore.BATCH_TIMEOUT_SECONDS * 1000L) XrayCore.TIMED_OUT else latency.toInt()
} catch (e: CancellationException) {
    throw e
} catch (_: ListenerFailure) {
    XrayCore.LISTENER_FAILED
} catch (_: InterruptedIOException) {
    XrayCore.TIMED_OUT
} catch (_: ProtocolException) {
    XrayCore.BAD_RESPONSE
} catch (e: IOException) {
    if (e.isTransientProbeFailure()) XrayCore.INTERRUPTED else XrayCore.FAILED
} catch (_: Exception) {
    XrayCore.FAILED
}

private suspend fun probeLatency(proxy: LoopbackProxy): Long {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(XrayCore.BATCH_TIMEOUT_SECONDS.toLong())
    try {
        proxy.awaitReady(deadline)
    } catch (_: IOException) {
        throw ListenerFailure()
    }
    return probeManualLatency(proxy, deadline, maxRetries = 1) { route, remaining, target ->
        measureXrayLatency(route, remaining, target)
    }
}

internal fun probeXrayNodes(
    context: Context, ids: List<String>, target: XrayProbe = XrayProbe.LATENCY
): Flow<XrayProbeUpdate> = flow {
    require(ids.size in 1..XrayNodeStore.MAX_NODES)
    val connected = CompletableDeferred<Messenger>()
    val groups = (ids.size + target.batchSize - 1) / target.batchSize
    val replies = Channel<XrayProbeUpdate>(ids.size + groups)
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            connected.complete(Messenger(service))
        }

        override fun onServiceDisconnected(name: ComponentName) {
            connected.completeExceptionally(IOException())
            replies.close(IOException())
        }

        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
    }
    var bound = false
    val receiver = Messenger(Handler(Looper.getMainLooper()) { reply ->
        val result = if (reply.sendingUid == Process.myUid()) reply.data.getIntArray(DELAYS) else null
        val update = when {
            result == null -> null
            reply.what == PROGRESS && target == XrayProbe.LATENCY && result.size == 1 ->
                XrayProbeUpdate.Progress(reply.arg1, result.single())
            reply.what in 0 until groups -> XrayProbeUpdate.Batch(reply.what * target.batchSize, result)
            else -> null
        }
        if (update == null || replies.trySend(update).isFailure) replies.close(IOException())
        true
    })
    try {
        val intent = Intent(context, XrayProbeService::class.java)
        if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) throw IOException()
        bound = true
        val service = withTimeoutOrNull(5_000L) { connected.await() } ?: throw IOException()
        currentCoroutineContext().ensureActive()
        service.send(Message.obtain().apply {
            what = if (target == XrayProbe.ROUTE) VERIFY_BACKUP else TEST_NODES
            replyTo = receiver
            data.putStringArrayList(NODE_IDS, ArrayList(ids))
        })
        for (offset in ids.indices step target.batchSize) {
            val size = minOf(target.batchSize, ids.size - offset)
            val pending = mutableMapOf<Int, Int>()
            // 进度不续期；即使已收到所有单项也必须等待停核确认。
            val batch = withTimeoutOrNull((XrayCore.BATCH_TIMEOUT_SECONDS + 5) * 1000L) {
                var complete: XrayProbeUpdate.Batch? = null
                while (complete == null) {
                    when (val item = replies.receive()) {
                        is XrayProbeUpdate.Progress -> {
                            check(item.index in offset until offset + size && item.index !in pending)
                            check(item.delayMs in XrayCore.LISTENER_FAILED..XrayCore.BATCH_TIMEOUT_SECONDS * 1000)
                            pending[item.index] = item.delayMs
                            emit(item)
                        }
                        is XrayProbeUpdate.Batch -> {
                            check(item.offset == offset && item.delays.size == size)
                            val min = if (target == XrayProbe.LATENCY) XrayCore.START_FAILED else XrayCore.TIMED_OUT
                            check(item.delays.all { it in min..XrayCore.BATCH_TIMEOUT_SECONDS * 1000 })
                            check(pending.all { (index, ms) -> item.delays[index - offset] == ms })
                            complete = item
                        }
                    }
                }
                complete
            } ?: throw IOException()
            emit(batch)
        }
    } finally {
        replies.cancel()
        if (bound) context.unbindService(connection)
    }
}
