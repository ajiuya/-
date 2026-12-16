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
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.domain.model.XrayNode
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val NODE_IDS = "nodes"
private const val DELAYS = "delays"

// libXray 的 pingBatch 和 runXray 共享进程级状态，不能在代理所在进程探测。
internal class XrayProbeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    override fun onBind(intent: Intent): IBinder? {
        if ((application as? AIEditorApp)?.isXrayProbeProcess != true) return null
        return Messenger(Handler(Looper.getMainLooper()) { request ->
            val receiver = request.replyTo
            if (request.sendingUid != Process.myUid() || receiver == null) return@Handler true
            val ids = request.data.getStringArrayList(NODE_IDS)
            if (ids == null || ids.size !in 1..XrayNodeStore.MAX_NODES || work?.isActive == true) {
                receiver.failProbe()
            } else {
                work = scope.launch { measure(ids, receiver) }
            }
            true
        }).binder
    }

    private suspend fun measure(ids: List<String>, receiver: Messenger) {
        try {
            val saved = XrayNodeStore(this).read()
            val nodes = if (ids.size == 1 && ids.single() == saved.backupId) {
                listOf(saved.nodes.single { it.id == saved.backupId })
            } else {
                check(saved.nodes.map { it.id } == ids)
                saved.nodes
            }
            XrayCore().pingGroups(nodes.map { it.parsed }) { index, delays ->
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

internal suspend fun XrayCore.pingGroups(nodes: List<XrayNode>, deliver: (Int, IntArray) -> Unit) {
    for ((index, group) in nodes.chunked(XrayCore.BATCH_SIZE).withIndex()) {
        val delays = try {
            probeLock.withLock {
                currentCoroutineContext().ensureActive()
                pingBatch(group)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            IntArray(group.size) { XrayCore.FAILED }
        }
        currentCoroutineContext().ensureActive()
        deliver(index, delays)
    }
}

internal fun probeXrayNodes(context: Context, ids: List<String>): Flow<IntArray> = flow {
    val connected = CompletableDeferred<Messenger>()
    val replies = Channel<IntArray>(Channel.BUFFERED)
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
    var expected = 0
    var bound = false
    val receiver = Messenger(Handler(Looper.getMainLooper()) { reply ->
        val result = reply.data.getIntArray(DELAYS)
        if (reply.sendingUid != Process.myUid() || reply.what != expected || result == null) {
            replies.close(IOException())
        } else {
            replies.trySend(result)
            expected++
        }
        true
    })
    try {
        val intent = Intent(context, XrayProbeService::class.java)
        if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) throw IOException()
        bound = true
        val service = withTimeoutOrNull(5_000L) { connected.await() } ?: throw IOException()
        currentCoroutineContext().ensureActive()
        service.send(Message.obtain().apply {
            replyTo = receiver
            data.putStringArrayList(NODE_IDS, ArrayList(ids))
        })
        for (offset in ids.indices step XrayCore.BATCH_SIZE) {
            val delays = withTimeoutOrNull((XrayCore.BATCH_TIMEOUT_SECONDS + 5) * 1000L) {
                replies.receive()
            } ?: throw IOException()
            check(delays.size == minOf(XrayCore.BATCH_SIZE, ids.size - offset))
            emit(delays)
        }
    } finally {
        replies.cancel()
        if (bound) context.unbindService(connection)
    }
}
