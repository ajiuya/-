package com.aicode.feature.agent.domain.container

import com.aicode.core.util.BoundedLineReader
import com.aicode.core.util.FileLogger
import com.aicode.core.util.LINE_TRUNCATED_NOTE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class SshCommandResources(private val command: Session.Command) {
    private val closing = AtomicBoolean(false)
    private val terminateRequested = AtomicBoolean(false)
    private val closed = CompletableDeferred<Boolean>()
    private var stdout: InputStream? = null
    private var stderr: InputStream? = null
    private var stdin: OutputStream? = null

    init {
        try {
            stdout = command.inputStream
            stderr = command.errorStream
            stdin = command.outputStream
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    val streams: List<InputStream> get() = listOfNotNull(stdout, stderr)

    fun close() = requestClose(terminate = true)

    private fun requestClose(terminate: Boolean) {
        if (terminate) terminateRequested.set(true)
        if (!closing.compareAndSet(false, true)) return
        // sshj 尚有迟到数据时先关闭 raw 流可能损坏共享连接；channel 必须先收尾。
        CoroutineScope(Dispatchers.IO).launch {
            // signal() 无法与 SSHJ 的远端 CLOSE 原子排序，使用通道自身的关闭握手。
            val channelClosed = runCatching {
                command.close()
                if (terminateRequested.get()) command.join()
            }.isSuccess
            val streamsClosed = channelClosed && listOfNotNull(stdout, stderr, stdin).map { stream ->
                runCatching { stream.close() }.isSuccess
            }.all { it }
            closed.complete(channelClosed && streamsClosed)
        }
    }

    suspend fun closeAndAwait(terminate: Boolean = false): Boolean = withContext(NonCancellable) {
        requestClose(terminate)
        val complete = withTimeoutOrNull(1_000L) { closed.await() } ?: false
        if (!complete) FileLogger.w("RemoteSshEngine", "SSH command cleanup is incomplete")
        complete
    }
}

internal suspend fun <T> runSshCommandIo(block: () -> T): T = try {
    runInterruptible { block() }
} catch (failure: Exception) {
    // sshj 可将线程中断转换成普通 IOException，先保留调用方的取消状态。
    currentCoroutineContext().ensureActive()
    throw failure
}

@OptIn(InternalCoroutinesApi::class)
internal fun drainSshOutput(resources: SshCommandResources): Flow<String> = channelFlow {
    coroutineScope {
        val hook = coroutineContext[Job]!!.invokeOnCompletion(onCancelling = true, invokeImmediately = true) {
            if (it != null) resources.close()
        }
        try {
            resources.streams.map { stream ->
                launch(Dispatchers.IO) {
                    val reader = BoundedLineReader(InputStreamReader(stream))
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = runSshCommandIo { reader.readLine() } ?: break
                        send(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text)
                    }
                }
            }.joinAll()
        } finally {
            hook.dispose()
        }
    }
}.buffer(16)

@OptIn(InternalCoroutinesApi::class)
internal fun drainSshOutputUnbounded(resources: SshCommandResources): Flow<String> = channelFlow {
    val hook = coroutineContext[Job]!!.invokeOnCompletion(onCancelling = true, invokeImmediately = true) {
        if (it != null) resources.close()
    }
    try {
        resources.streams.map { stream ->
            launch(Dispatchers.IO) {
                val readingContext = currentCoroutineContext()
                val borrowed = object : FilterInputStream(stream) {
                    override fun close() = Unit
                }
                runSshCommandIo {
                    readCommandOutputChunks(borrowed) { chunk ->
                        readingContext.ensureActive()
                        trySendBlocking(chunk).getOrThrow()
                    }
                }
            }
        }.joinAll()
    } finally {
        hook.dispose()
    }
}.buffer(16)
