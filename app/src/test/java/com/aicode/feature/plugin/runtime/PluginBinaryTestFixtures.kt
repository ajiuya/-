package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeTaskResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PluginBinaryPipe : AutoCloseable {
    private class Input : InputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>(64)
        private var chunk = ByteArray(0)
        private var position = 0
        private val ended = AtomicBoolean()
        val reading = CompletableDeferred<Unit>()
        fun feed(bytes: ByteArray, offset: Int, length: Int) {
            check(!ended.get())
            var at = offset
            while (at < offset + length) {
                val end = minOf(at + 8192, offset + length)
                check(queue.offer(bytes.copyOfRange(at, end), 5, TimeUnit.SECONDS))
                at = end
            }
        }
        override fun read(): Int {
            val single = ByteArray(1)
            return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            reading.complete(Unit)
            if (position == chunk.size) {
                if (ended.get()) return -1
                chunk = queue.poll(10, TimeUnit.SECONDS) ?: error("Fixture read deadline exceeded")
                position = 0
                if (chunk.isEmpty()) return -1
            }
            val count = minOf(length, chunk.size - position)
            chunk.copyInto(bytes, offset, position, position + count)
            position += count
            return count
        }
        override fun close() { if (ended.compareAndSet(false, true)) { queue.clear(); queue.offer(ByteArray(0)) } }
    }
    private val toClient = Input()
    private val toServer = Input()
    val clientClosed = AtomicBoolean()
    private fun output(input: Input) = object : OutputStream() {
        override fun write(value: Int) { write(byteArrayOf(value.toByte())) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { input.feed(bytes, offset, length) }
        override fun close() { input.close() }
    }
    val client = object : BinarySocketConnection {
        override val inputStream: InputStream = toClient
        override val outputStream = output(toServer)
        override fun close() { clientClosed.set(true); toClient.close(); toServer.close() }
    }
    val server = object : BinarySocketConnection {
        override val inputStream: InputStream = toServer
        override val outputStream = output(toClient)
        override fun close() { toClient.close(); toServer.close() }
    }
    val clientReading: CompletableDeferred<Unit> get() = toClient.reading
    suspend fun receive(): BinaryFrame = withContext(Dispatchers.IO) { requireNotNull(PluginBinaryCodec.readFrame(server.inputStream)) }
    suspend fun send(type: BinaryFrameType, id: UInt = 0u, meta: JsonObject = JsonObject(emptyMap()), raw: ByteArray = BinaryFrame.EMPTY_BYTES) {
        withContext(Dispatchers.IO) { PluginBinaryCodec.writeFrame(server.outputStream, BinaryFrame(type, id, PluginBinaryCodec.encodeMeta(meta), raw)) }
    }
    suspend fun authenticate(window: Boolean = false) {
        val ping = receive()
        check(ping.type == BinaryFrameType.PING && ping.streamId == 0u)
        send(BinaryFrameType.PONG, meta = buildJsonObject {
            put("ok", true)
            if (window) {
                check(PluginBinaryCodec.decodeMeta(ping.meta)["window"] == kotlinx.serialization.json.JsonPrimitive(PluginBinaryCodec.STREAM_WINDOW_BYTES))
                put("window", PluginBinaryCodec.STREAM_WINDOW_BYTES)
            }
        })
    }
    fun config(timeoutMs: Long = 2_000) = PluginIpcConfig("/root/.aicode/plugins/.ipc/fixture/s", "fixture-token", BinaryConnector { client }, announcementTimeoutMs = timeoutMs)
    fun announce(process: PluginFakeProcess) = process.send(buildJsonObject {
        put("jsonrpc", "2.0"); put("method", "ipc.ready")
        put("params", buildJsonObject { put("socket", "/root/.aicode/plugins/.ipc/fixture/s") })
    })
    override fun close() { client.close(); server.close() }
}

internal class PluginCleanupProcess(
    val delegate: Process = PluginFakeProcess(),
    private val result: LocalRuntimeCleanup,
    private val cleanupGate: CompletableDeferred<Unit>? = null
) : LocalRuntimeProcess() {
    override val instanceId = "fixture-instance"
    override val launchId = "fixture-launch"
    override val taskState = MutableStateFlow<LocalRuntimeTaskResult?>(LocalRuntimeTaskResult.Exited(0, null))
    override val cleanupState = MutableStateFlow<LocalRuntimeCleanup?>(null)
    val stopped = CompletableDeferred<Unit>()
    override suspend fun awaitTaskExit(): LocalRuntimeTaskResult = LocalRuntimeTaskResult.Exited(0, null)
    override suspend fun awaitCleanup(): LocalRuntimeCleanup {
        cleanupGate?.await()
        cleanupState.value = result
        return result
    }
    override fun resize(columns: Int, rows: Int) = false
    override fun signal(signal: Int) = false
    override fun stop() { delegate.destroy(); stopped.complete(Unit) }
    override fun destroy() = stop()
    override fun destroyForcibly(): Process { stop(); return this }
    override fun getOutputStream(): OutputStream = delegate.outputStream
    override fun getInputStream(): InputStream = delegate.inputStream
    override fun getErrorStream(): InputStream = delegate.errorStream
    override fun waitFor(): Int = delegate.waitFor()
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = delegate.waitFor(timeout, unit)
    override fun exitValue(): Int = delegate.exitValue()
    override fun isAlive(): Boolean = delegate.isAlive
}

internal fun completedDependencyDelegate() = object : Process() {
    override fun getOutputStream() = ByteArrayOutputStream()
    override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
    override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
    override fun waitFor() = 0
    override fun waitFor(timeout: Long, unit: TimeUnit) = true
    override fun exitValue() = 0
    override fun isAlive() = false
    override fun destroy() { }
}
