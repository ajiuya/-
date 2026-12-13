package com.aicode.feature.plugin.runtime

import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

data class BinaryResult(
    val meta: JsonObject = JsonObject(emptyMap()),
    val payload: ByteArray = BinaryFrame.EMPTY_BYTES
)

data class BinaryStreamChunk(
    val meta: JsonObject = JsonObject(emptyMap()),
    val payload: ByteArray = BinaryFrame.EMPTY_BYTES,
    val ended: Boolean = false
)

internal class BinaryHostRequest(
    val checkCurrent: () -> Unit,
    val invoke: suspend (ByteArray) -> BinaryResult,
    private val release: () -> Unit = {}
) : AutoCloseable {
    private val closed = AtomicBoolean()
    override fun close() { if (closed.compareAndSet(false, true)) release() }
}

internal class PluginBinaryChannel(
    private val connector: BinaryConnector,
    private val ipcToken: String,
    private val captureInvocation: () -> Any? = { null },
    private val releaseInvocation: (Any?) -> Unit = {},
    private val retainCancelledRequest: () -> Boolean = { false },
    private val prepareRequest: (Any?, String, JsonObject) -> BinaryHostRequest = { _, _, _ ->
        BinaryHostRequest({}, { throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "Plugin invocation context is required") })
    },
    private val onEvent: (Any?, String, kotlinx.serialization.json.JsonElement, ByteArray) -> Unit = { _, _, _, _ -> },
    private val checkCurrent: () -> Unit = {},
    private val onClosed: (PluginProcessException) -> Unit = {},
    private val outputBudget: PluginOutputBudget = PluginOutputBudget(),
    private val inputBudget: PluginOutputBudget = PluginOutputBudget(PLUGIN_MAX_INPUT_BYTES, "PLUGIN_INPUT_LIMIT"),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val handshakeTimeoutMs: Long = 5_000L,
    private val partialTimeoutMs: Long = 5_000L,
    private val chunkSize: Int = PluginBinaryCodec.DEFAULT_CHUNK_BYTES,
    private val retainTimedOutRequest: () -> Boolean = { false }
) : AutoCloseable {
    private data class StreamItem(val chunk: BinaryStreamChunk, val cost: Int)
    private class Credit {
        val available = AtomicInteger(PluginBinaryCodec.STREAM_WINDOW_BYTES)
        val changed = Channel<Unit>(Channel.CONFLATED)
    }
    private class Pending(val signals: Channel<StreamItem>? = null, val upload: Boolean = false) {
        val response = CompletableDeferred<BinaryResult>()
        val credit = Credit()
        var receiveCredit = PluginBinaryCodec.STREAM_WINDOW_BYTES
        var meta = JsonObject(emptyMap())
        val bytes = ByteArrayOutputStream()
        var streamed = false
        var receivedHeader = false
        @Volatile var sent = false
        @Volatile var finished = false
        @Volatile var draining = false
        var expiry: Job? = null
        @Volatile var uploadEnding = false
        var size = 0
        var metaSize = 0
    }
    private class Inbound(val handler: BinaryHostRequest, var assembling: Boolean) {
        val credit = Credit()
        val bytes = ByteArrayOutputStream()
        var job: Job? = null
        var deadline: Job? = null
        var size = 0
    }

    private val lock = Any()
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)
    private val connectMutex = Mutex()
    private val writeMutex = Mutex()
    private val writes = PluginRequestBudget(PLUGIN_MAX_HOST_REQUESTS)
    private val pending = ConcurrentHashMap<UInt, Pending>()
    private val inbound = ConcurrentHashMap<UInt, Inbound>()
    private val stopped = CompletableDeferred<Unit>()
    private var nextId = 1u
    private var lastPeerId = 0x80000000u
    private var callbacksQuarantined = false
    private var writingCallback = false
    private var connection: BinarySocketConnection? = null
    private var connecting: BinarySocketConnection? = null
    @Volatile private var windowNegotiated = false
    @Volatile private var connected = false
    @Volatile private var failure: PluginProcessException? = null
    val isConnected: Boolean get() = connected && failure == null

    init {
        require(handshakeTimeoutMs in 1..120_000L && partialTimeoutMs in 1..120_000L)
        require(chunkSize in 1..PluginBinaryCodec.DEFAULT_CHUNK_BYTES)
    }

    suspend fun connect() = connectMutex.withLock {
        failure?.let { throw it }
        if (connected) return@withLock
        val task = scope.async {
            var acquired: BinarySocketConnection? = null
            try {
                checkCurrent()
                val conn = connector.connect()
                acquired = conn
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    failure?.let { throw it }
                    owner.ensureActive()
                    connecting = conn
                }
                checkCurrent()
                val ping = makeFrame(BinaryFrameType.PING, 0u, buildJsonObject {
                    put("token", ipcToken); put("window", PluginBinaryCodec.STREAM_WINDOW_BYTES)
                })
                inputBudget.consume(PluginBinaryCodec.HEADER_BYTES + ping.meta.size)
                PluginBinaryCodec.writeFrame(conn.outputStream, ping)
                val pong = readFrame(conn, false).first
                if (pong == null || pong.type != BinaryFrameType.PONG || pong.streamId != 0u || pong.payload.isNotEmpty() ||
                    PluginBinaryCodec.decodeMeta(pong.meta)["ok"] != JsonPrimitive(true)) {
                    throw PluginProcessException("PLUGIN_IPC_AUTH_FAILED", "IPC authentication failed")
                }
                val pongMeta = PluginBinaryCodec.decodeMeta(pong.meta)
                if (pongMeta.keys.any { it !in setOf("ok", "window") } ||
                    pongMeta.containsKey("window") && pongMeta["window"] != JsonPrimitive(PluginBinaryCodec.STREAM_WINDOW_BYTES)) invalid()
                windowNegotiated = pongMeta["window"] == JsonPrimitive(PluginBinaryCodec.STREAM_WINDOW_BYTES)
                checkCurrent()
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    failure?.let { throw it }
                    connecting = null
                    connection = conn
                    connected = true
                    acquired = null
                    scope.launch { readLoop(conn) }
                }
            } finally {
                acquired?.let { runCatching { it.close() } }
            }
        }
        try {
            withTimeoutOrNull(handshakeTimeoutMs) { task.await() }
                ?: throw PluginProcessException("PLUGIN_IPC_HANDSHAKE_FAILED", "IPC connection or authentication timed out")
        } catch (error: Exception) {
            val reason = when (error) {
                is PluginProcessException -> error
                is CancellationException -> PluginProcessException("PLUGIN_CANCELLED", "IPC connection was cancelled")
                else -> PluginProcessException("PLUGIN_IPC_HANDSHAKE_FAILED", "IPC connection or authentication failed")
            }
            close(reason)
            if (error is CancellationException) throw error
            throw reason
        }
    }

    suspend fun request(
        method: String,
        metaParams: JsonObject = JsonObject(emptyMap()),
        payload: ByteArray = BinaryFrame.EMPTY_BYTES,
        timeoutMs: Long = 120_000L,
        checkInvocation: () -> Unit = {}
    ): BinaryResult = exchange(method, payload.size, timeoutMs, Pending()) { id, state ->
        sendRequest(id, method, metaParams, payload, checkInvocation)
        state.sent = true
        state.response.await()
    }

    fun openStream(
        method: String,
        metaParams: JsonObject = JsonObject(emptyMap()),
        payload: ByteArray = BinaryFrame.EMPTY_BYTES,
        timeoutMs: Long = 120_000L,
        checkInvocation: () -> Unit = {}
    ): Flow<BinaryStreamChunk> = flow {
        val capacity = if (windowNegotiated) PluginBinaryCodec.STREAM_WINDOW_BYTES / PluginBinaryCodec.MIN_STREAM_FRAME_COST + 1
            else PLUGIN_MAX_INVOCATIONS
        val signals = Channel<StreamItem>(capacity)
        exchange(method, payload.size, timeoutMs, Pending(signals)) { id, state ->
            sendRequest(id, method, metaParams, payload, checkInvocation, streaming = true)
            state.sent = true
            for (item in signals) {
                emit(item.chunk)
                failure?.let { throw it }
                if (item.cost > 0) releaseCredit(id, state, item.cost)
            }
            state.response.await()
        }
    }

    suspend fun upload(
        method: String,
        metaParams: JsonObject,
        payload: Flow<ByteArray>,
        timeoutMs: Long = 120_000L,
        checkInvocation: () -> Unit = {}
    ): BinaryResult {
        if (!windowNegotiated) throw PluginProcessException("PLUGIN_IPC_UNAVAILABLE", "Streaming upload was not negotiated; request was not sent")
        return exchange(method, 0, timeoutMs, Pending(upload = true)) { id, state ->
            send(makeFrame(BinaryFrameType.REQ, id, buildJsonObject {
                put("method", method); put("params", metaParams); put("upload", true)
            }), checkInvocation)
            coroutineScope {
                val sender = launch {
                    var size = 0L
                    payload.collect { bytes ->
                        size += bytes.size
                        if (size > PluginBinaryCodec.MAX_PAYLOAD_BYTES) inputLimit()
                        var offset = 0
                        while (offset < bytes.size) {
                            val end = minOf(offset + chunkSize, bytes.size)
                            val cost = PluginBinaryCodec.streamFrameCost(0, end - offset)
                            takeCredit(state.credit, cost)
                            send(BinaryFrame(BinaryFrameType.STREAM_DATA, id, payload = bytes.copyOfRange(offset, end)), checkInvocation)
                            offset = end
                        }
                    }
                    state.uploadEnding = true
                    send(BinaryFrame(BinaryFrameType.STREAM_END, id), checkInvocation)
                    state.sent = true
                }
                try {
                    val result = state.response.await()
                    if (!state.uploadEnding) throw PluginProcessException("PLUGIN_UPLOAD_INCOMPLETE", "Plugin returned before the upload ended")
                    sender.join()
                    result
                } finally { sender.cancelAndJoin() }
            }
        }
    }

    private suspend fun sendRequest(id: UInt, method: String, params: JsonObject, payload: ByteArray,
        checkInvocation: () -> Unit, streaming: Boolean = false) {
        val chunked = payload.size > chunkSize
        send(makeFrame(BinaryFrameType.REQ, id, buildJsonObject {
            put("method", method); put("params", params)
            if (streaming && windowNegotiated) put("stream", true)
            if (chunked) put("streamed", true)
        }, if (chunked) BinaryFrame.EMPTY_BYTES else payload), checkInvocation)
        if (chunked) sendChunks(id, payload, checkInvocation)
    }

    private suspend fun <T : Any> exchange(
        method: String, payloadBytes: Int, timeoutMs: Long, state: Pending,
        block: suspend (UInt, Pending) -> T
    ): T {
        if (method.isBlank() || method.length > 128 || payloadBytes > PluginBinaryCodec.MAX_PAYLOAD_BYTES || timeoutMs !in 1..120_000L) invalid()
        val id = synchronized(lock) {
            ensureConnected()
            if (pending.size >= PLUGIN_MAX_INVOCATIONS) throw PluginProcessException("PLUGIN_BUSY", "IPC pending request limit reached")
            if (nextId > 0x7fffffffu) invalid()
            val allocated = nextId++
            pending[allocated] = state
            allocated
        }
        try {
            val result = withTimeoutOrNull(timeoutMs) { block(id, state).also { failure?.let { throw it } } }
            if (result != null) return result
            currentCoroutineContext().ensureActive()
            failure?.let { throw it }
            if (!state.sent || state.finished || !isConnected || !quarantineCallbacks() || !retainTimedOutRequest()) {
                throw PluginProcessException("PLUGIN_TIMEOUT", "IPC request timed out")
            }
            cancelRequest(id, state)
            currentCoroutineContext().ensureActive()
            failure?.let { throw it }
        } catch (error: Exception) {
            val reason = when (error) {
                is PluginProcessException -> error
                is CancellationException -> PluginProcessException("PLUGIN_CANCELLED", "IPC request was cancelled")
                else -> PluginProcessException("PLUGIN_STREAM_FAILED", "IPC request failed")
            }
            if (error is CancellationException && error !is TimeoutCancellationException && isConnected && retainCancelledRequest()) {
                cancelRequest(id, state)
                throw error
            }
            close(reason)
            if (error is CancellationException) throw error
            throw reason
        } finally {
            if (!state.draining || state.finished) pending.remove(id, state)
            state.signals?.cancel()
            state.credit.changed.cancel()
        }
        throw IsolatedPluginTimeout()
    }

    private fun quarantineCallbacks(): Boolean = synchronized(lock) {
        callbacksQuarantined = true
        failure == null && !writingCallback && inbound.isEmpty()
    }

    private suspend fun cancelRequest(id: UInt, state: Pending) {
        val cancel = synchronized(state) {
            if (state.finished || state.draining) false else {
                state.draining = true
                state.bytes.reset()
                state.signals?.cancel()
                state.expiry = scope.launch {
                    delay(partialTimeoutMs)
                    if (pending[id] === state && !state.finished) close(PluginProcessException("PLUGIN_CANCEL_UNKNOWN", "IPC cancellation was not acknowledged"))
                }
                true
            }
        }
        if (!cancel) return
        try {
            withContext(NonCancellable) {
                withTimeout(partialTimeoutMs) {
                    send(makeFrame(BinaryFrameType.STREAM_END, id, buildJsonObject { put("cancelled", true) }))
                }
            }
        } catch (_: Exception) {
            close(PluginProcessException("PLUGIN_CANCEL_UNKNOWN", "IPC cancellation delivery could not be verified"))
        }
    }

    suspend fun sendEvent(name: String, payload: kotlinx.serialization.json.JsonElement, rawPayload: ByteArray = BinaryFrame.EMPTY_BYTES) {
        if (name.isBlank() || name.length > 128) invalid()
        send(makeFrame(BinaryFrameType.EVENT, 0u, buildJsonObject { put("name", name); put("payload", payload) }, rawPayload))
    }

    private suspend fun send(frame: BinaryFrame, check: () -> Unit = {}) {
        if (frame.meta.size > PluginBinaryCodec.MAX_META_BYTES || frame.payload.size > PluginBinaryCodec.MAX_PAYLOAD_BYTES) inputLimit()
        if (!writes.acquire()) throw PluginProcessException("PLUGIN_BUSY", "IPC write backpressure limit reached")
        val caller = currentCoroutineContext()[Job]
        val task = scope.async {
            writeMutex.withLock {
                caller?.ensureActive()
                checkCurrent()
                check()
                val callback = frame.streamId > 0x80000000u
                val conn = synchronized(lock) {
                    ensureConnected()
                    if (callback) {
                        checkCallbacksAllowed()
                        writingCallback = true
                    }
                    requireNotNull(connection)
                }
                try {
                    inputBudget.consume(PluginBinaryCodec.HEADER_BYTES + frame.meta.size + frame.payload.size)
                    PluginBinaryCodec.writeFrame(conn.outputStream, frame)
                    caller?.ensureActive()
                    check()
                    checkCurrent()
                } finally {
                    if (callback) synchronized(lock) { writingCallback = false }
                }
            }
        }
        task.invokeOnCompletion { writes.release() }
        task.await()
    }

    private suspend fun sendChunks(id: UInt, bytes: ByteArray, check: () -> Unit = {}, credit: Credit? = null) {
        var position = 0
        while (position < bytes.size) {
            val end = minOf(position + chunkSize, bytes.size)
            if (credit != null && windowNegotiated) takeCredit(credit, PluginBinaryCodec.streamFrameCost(0, end - position))
            send(BinaryFrame(BinaryFrameType.STREAM_DATA, id, payload = bytes.copyOfRange(position, end)), check)
            position = end
        }
        if (credit != null && windowNegotiated) takeCredit(credit, PluginBinaryCodec.streamFrameCost(0, 0))
        send(BinaryFrame(BinaryFrameType.STREAM_END, id), check)
    }

    private suspend fun takeCredit(credit: Credit, cost: Int) {
        if (cost !in 1..PluginBinaryCodec.STREAM_WINDOW_BYTES) limit()
        while (true) {
            failure?.let { throw it }
            val available = credit.available.get()
            if (available >= cost && credit.available.compareAndSet(available, available - cost)) return
            if (available < cost) credit.changed.receive()
        }
    }

    private fun updateCredit(credit: Credit, frame: BinaryFrame, meta: JsonObject) {
        if (!windowNegotiated || frame.payload.isNotEmpty() || meta.keys != setOf("bytes")) invalid()
        val bytes = (meta["bytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
        while (true) {
            val available = credit.available.get()
            if (bytes !in 1..PluginBinaryCodec.STREAM_WINDOW_BYTES || available.toLong() + bytes > PluginBinaryCodec.STREAM_WINDOW_BYTES) invalid()
            if (credit.available.compareAndSet(available, available + bytes)) break
        }
        credit.changed.trySend(Unit)
    }

    private suspend fun releaseCredit(id: UInt, state: Pending, cost: Int) {
        synchronized(state) {
            if (state.finished || state.draining || failure != null) return
            state.receiveCredit += cost
        }
        send(makeFrame(BinaryFrameType.WINDOW_UPDATE, id, buildJsonObject { put("bytes", cost) }))
    }

    private fun readFrame(conn: BinarySocketConnection, capture: Boolean): Pair<BinaryFrame?, Any?> {
        var snapshot: Any? = null
        var deadline: Job? = null
        try {
            val value = PluginBinaryCodec.readFrame(conn.inputStream,
                onStart = {
                    if (capture) snapshot = captureInvocation()
                    deadline = scope.launch { delay(partialTimeoutMs); close(PluginProcessException("PLUGIN_IPC_TRUNCATED", "IPC partial frame timed out")) }
                },
                checkCurrent = { checkCurrent(); failure?.let { throw it } },
                onBytes = outputBudget::consume,
                beforeBody = outputBudget::checkAvailable)
            return value to snapshot
        } catch (error: Throwable) {
            if (capture) releaseInvocation(snapshot)
            throw error
        } finally { deadline?.cancel() }
    }

    private suspend fun readLoop(conn: BinarySocketConnection) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val (frame, snapshot) = readFrame(conn, true)
                try {
                    if (frame == null) throw PluginProcessException("PLUGIN_EXITED", "IPC connection closed")
                    dispatch(frame, snapshot)
                } finally { releaseInvocation(snapshot) }
            }
        } catch (error: Exception) {
            close(when (error) {
                is PluginProcessException -> error
                is CancellationException -> PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "IPC invocation context ended")
                else -> PluginProcessException("PLUGIN_STREAM_FAILED", "IPC stream failed")
            })
        }
    }

    private suspend fun dispatch(frame: BinaryFrame, snapshot: Any?) {
        val meta = PluginBinaryCodec.decodeMeta(frame.meta)
        when (frame.type) {
            BinaryFrameType.PING -> {
                if (frame.streamId != 0u || frame.payload.isNotEmpty() || meta.containsKey("token")) invalid()
                send(makeFrame(BinaryFrameType.PONG, 0u, meta))
            }
            BinaryFrameType.PONG -> invalid()
            BinaryFrameType.WINDOW_UPDATE -> {
                val call = pending[frame.streamId]
                val request = inbound[frame.streamId]
                when {
                    call != null -> if (call.upload) updateCredit(call.credit, frame, meta) else invalid()
                    request != null -> updateCredit(request.credit, frame, meta)
                    else -> {
                        val bytes = (meta["bytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
                        if (!windowNegotiated || frame.payload.isNotEmpty() || meta.keys != setOf("bytes") ||
                            bytes !in 1..PluginBinaryCodec.STREAM_WINDOW_BYTES ||
                            !(frame.streamId in 1u until nextId || frame.streamId in 0x80000001u..lastPeerId)) invalid()
                    }
                }
            }
            BinaryFrameType.EVENT -> {
                if (frame.streamId != 0u || meta.keys.any { it !in setOf("name", "payload") }) invalid()
                val name = string(meta, "name")
                synchronized(lock) { checkCallbacksAllowed() }
                onEvent(snapshot, name, meta["payload"] ?: kotlinx.serialization.json.JsonNull, frame.payload)
            }
            BinaryFrameType.REQ -> receiveRequest(frame, meta, snapshot)
            else -> if (frame.streamId in 1u..0x7fffffffu) receiveResponse(frame, meta)
                else receiveRequestPart(frame, meta)
        }
    }

    private fun checkCallbacksAllowed() {
        if (callbacksQuarantined) throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "IPC callbacks were isolated after timeout")
    }

    private fun receiveRequest(frame: BinaryFrame, meta: JsonObject, snapshot: Any?) {
        if (frame.streamId <= 0x80000000u || meta.keys.any { it !in setOf("method", "params", "streamed") }) invalid()
        val method = string(meta, "method")
        val params = meta["params"]?.let { it as? JsonObject ?: invalid() } ?: JsonObject(emptyMap())
        val streamed = flag(meta, "streamed")
        synchronized(lock) {
            failure?.let { throw it }
            checkCallbacksAllowed()
            if (frame.streamId <= lastPeerId || inbound.containsKey(frame.streamId)) invalid()
            if (inbound.size >= PLUGIN_MAX_HOST_REQUESTS) throw PluginProcessException("PLUGIN_HOST_BUSY", "IPC inbound request limit reached")
            lastPeerId = frame.streamId
            val handler = prepareRequest(snapshot, method, params)
            val state = Inbound(handler, streamed)
            inbound[frame.streamId] = state
            try {
                append(state.bytes, state.size, frame.payload, frame.meta.size).also { state.size = it }
                if (streamed) {
                    state.deadline = scope.launch {
                        delay(partialTimeoutMs)
                        close(PluginProcessException("PLUGIN_IPC_TRUNCATED", "IPC request payload timed out"))
                    }
                } else dispatchRequest(frame.streamId, state)
            } catch (error: Throwable) {
                inbound.remove(frame.streamId, state)
                state.handler.close()
                throw error
            }
        }
    }

    private fun receiveRequestPart(frame: BinaryFrame, meta: JsonObject) {
        val state = inbound[frame.streamId] ?: invalid()
        if ((frame.type == BinaryFrameType.ERR || frame.type == BinaryFrameType.STREAM_END && flag(meta, "cancelled"))) {
            if (frame.payload.isNotEmpty()) invalid()
            state.job?.cancel()
            if (state.job == null) finishInbound(frame.streamId, state)
            return
        }
        if (!state.assembling || frame.type !in setOf(BinaryFrameType.STREAM_DATA, BinaryFrameType.STREAM_END)) invalid()
        state.handler.checkCurrent()
        if (meta.keys.any { it != "cancelled" }) invalid()
        if (frame.type == BinaryFrameType.STREAM_DATA && frame.payload.isEmpty()) invalid()
        state.size = append(state.bytes, state.size, frame.payload, frame.meta.size)
        if (frame.type == BinaryFrameType.STREAM_END) {
            state.assembling = false
            state.deadline?.cancel()
            dispatchRequest(frame.streamId, state)
        }
    }

    private fun dispatchRequest(id: UInt, state: Inbound) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                state.handler.checkCurrent()
                synchronized(lock) { checkCallbacksAllowed() }
                val result = state.handler.invoke(state.bytes.toByteArray())
                state.handler.checkCurrent()
                if (PluginBinaryCodec.encodeMeta(result.meta).size > PluginBinaryCodec.MAX_META_BYTES || result.payload.size > PluginBinaryCodec.MAX_PAYLOAD_BYTES) limit()
                if (result.payload.size <= chunkSize) {
                    send(makeFrame(BinaryFrameType.RESP, id, result.meta, result.payload), state.handler.checkCurrent)
                } else {
                    val header = makeFrame(BinaryFrameType.RESP, id, JsonObject(result.meta + ("streamed" to JsonPrimitive(true))))
                    if (windowNegotiated) takeCredit(state.credit, PluginBinaryCodec.streamFrameCost(header.meta.size, 0))
                    send(header, state.handler.checkCurrent)
                    sendChunks(id, result.payload, state.handler.checkCurrent, state.credit)
                }
            } catch (cancelled: CancellationException) {
                if (failure == null && currentCoroutineContext()[Job]?.isActive == true) {
                    close(PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "IPC callback context ended"))
                }
            } catch (error: Exception) {
                try {
                    state.handler.checkCurrent()
                    val code = when (error) {
                        is PluginProcessException -> error.code
                        is PluginHostException -> error.code
                        is com.aicode.feature.agent.domain.container.ContainerNotInitializedException -> com.aicode.feature.agent.domain.container.ContainerNotInitializedException.CODE
                        else -> "HOST_ERROR"
                    }
                    send(makeFrame(BinaryFrameType.ERR, id, buildJsonObject { put("code", code.take(64)); put("message", "Plugin host request failed") }), state.handler.checkCurrent)
                } catch (_: Exception) {
                    close(PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "IPC callback context ended"))
                }
            }
        }
        state.job = job
        job.invokeOnCompletion { finishInbound(id, state) }
        job.start()
    }

    private fun finishInbound(id: UInt, state: Inbound) {
        if (inbound.remove(id, state)) {
            state.deadline?.cancel()
            state.credit.changed.cancel()
            state.handler.close()
        }
    }

    private suspend fun receiveResponse(frame: BinaryFrame, meta: JsonObject) {
        val state = pending[frame.streamId] ?: invalid()
        val cost = if (windowNegotiated && (frame.type in setOf(BinaryFrameType.STREAM_DATA, BinaryFrameType.STREAM_END) ||
                frame.type == BinaryFrameType.RESP && flag(meta, "streamed"))) PluginBinaryCodec.streamFrameCost(frame.meta.size, frame.payload.size) else 0
        synchronized(state) {
            if (state.finished) invalid()
            // The SDK sends this terminal acknowledgement out of band even when the
            // consumer has used its last credit. No data or result can bypass the window.
            val cancelAck = state.draining && frame.type == BinaryFrameType.STREAM_END &&
                frame.payload.isEmpty() && meta.size == 1 && meta["cancelled"] == JsonPrimitive(true)
            if (!cancelAck) {
                if (cost > state.receiveCredit) throw PluginProcessException("PLUGIN_STREAM_BACKPRESSURE", "IPC peer exceeded the receive window")
                state.receiveCredit -= cost
            }
            if (state.draining) {
                drainResponse(frame, meta, state)
                return
            }
            acceptResponse(frame, meta, state, cost)
        }
        if (state.signals == null && cost > 0 && !state.finished) releaseCredit(frame.streamId, state, cost)
    }

    private fun acceptResponse(frame: BinaryFrame, meta: JsonObject, state: Pending, cost: Int) {
        when (frame.type) {
            BinaryFrameType.ERR -> {
                if (frame.payload.isNotEmpty()) invalid()
                val error = remoteError(meta)
                state.finished = true
                state.response.completeExceptionally(error)
                state.signals?.close(error)
                pending.remove(frame.streamId, state)
            }
            BinaryFrameType.RESP -> {
                if (state.receivedHeader || state.streamed) invalid()
                state.receivedHeader = true
                state.streamed = flag(meta, "streamed")
                state.meta = meta
                state.size = accumulate(state, frame)
                deliverChunk(state, BinaryStreamChunk(meta, frame.payload, !state.streamed), cost)
                if (!state.streamed) finishResponse(state)
            }
            BinaryFrameType.STREAM_DATA, BinaryFrameType.STREAM_END -> {
                if (state.receivedHeader && !state.streamed) invalid()
                state.streamed = true
                if (flag(meta, "cancelled") || flag(meta, "cancel")) throw PluginProcessException("PLUGIN_CANCELLED", "IPC response was cancelled")
                if (meta["ok"] == JsonPrimitive(false)) throw remoteError(meta)
                if (meta.containsKey("error")) {
                    val error = meta["error"] as? JsonObject ?: invalid()
                    val failure = remoteError(error)
                    state.finished = true
                    state.response.completeExceptionally(failure)
                    state.signals?.close(failure)
                    pending.remove(frame.streamId, state)
                    return
                }
                if (frame.type == BinaryFrameType.STREAM_DATA && frame.payload.isEmpty() && meta.isEmpty()) invalid()
                state.size = accumulate(state, frame)
                state.meta = JsonObject(state.meta + meta)
                deliverChunk(state, BinaryStreamChunk(meta, frame.payload, frame.type == BinaryFrameType.STREAM_END), cost)
                if (frame.type == BinaryFrameType.STREAM_END) finishResponse(state)
            }
            else -> invalid()
        }
    }

    private fun drainResponse(frame: BinaryFrame, meta: JsonObject, state: Pending) {
        state.metaSize += frame.meta.size
        state.size += frame.payload.size
        if (state.metaSize > PluginBinaryCodec.MAX_META_BYTES || state.size > PluginBinaryCodec.MAX_PAYLOAD_BYTES) limit()
        val finished = when (frame.type) {
            BinaryFrameType.ERR -> {
                if (frame.payload.isNotEmpty()) invalid()
                true
            }
            BinaryFrameType.RESP -> {
                if (state.receivedHeader || state.streamed) invalid()
                state.receivedHeader = true
                state.streamed = flag(meta, "streamed")
                !state.streamed
            }
            BinaryFrameType.STREAM_DATA, BinaryFrameType.STREAM_END -> {
                val end = frame.type == BinaryFrameType.STREAM_END
                if (!end && frame.payload.isEmpty() && meta.isEmpty()) invalid()
                if ((flag(meta, "cancelled") || flag(meta, "cancel")) && (!end || frame.payload.isNotEmpty())) invalid()
                if (meta.containsKey("error") && meta["error"] !is JsonObject) invalid()
                state.streamed = true
                end
            }
            else -> invalid()
        }
        if (finished) {
            state.finished = true
            state.expiry?.cancel()
            pending.remove(frame.streamId, state)
        }
    }

    private fun deliverChunk(state: Pending, chunk: BinaryStreamChunk, cost: Int) {
        if (state.signals?.trySend(StreamItem(chunk, cost))?.isFailure == true) {
            throw PluginProcessException("PLUGIN_STREAM_BACKPRESSURE", "IPC stream consumer exceeded its bounded queue")
        }
    }

    private fun finishResponse(state: Pending) {
        state.finished = true
        state.response.complete(BinaryResult(state.meta, state.bytes.toByteArray()))
        state.signals?.close()
    }

    private fun accumulate(state: Pending, frame: BinaryFrame): Int {
        state.metaSize += frame.meta.size
        if (state.metaSize > PluginBinaryCodec.MAX_META_BYTES) limit()
        val next = state.size.toLong() + frame.payload.size
        if (next > PluginBinaryCodec.MAX_PAYLOAD_BYTES) limit()
        if (state.signals == null) state.bytes.write(frame.payload)
        return next.toInt()
    }

    private fun append(output: ByteArrayOutputStream, previous: Int, payload: ByteArray, metaBytes: Int): Int {
        val next = previous.toLong() + payload.size + metaBytes
        if (next > PLUGIN_MAX_LINE_BYTES) limit()
        output.write(payload)
        return next.toInt()
    }

    override fun close() = close(PluginProcessException("PLUGIN_CLOSED", "IPC channel closed"))

    internal fun close(error: PluginProcessException) {
        synchronized(lock) {
            if (failure != null) return
            failure = error
            connected = false
            runCatching { connecting?.close() }
            runCatching { connection?.close() }
            connecting = null
            connection = null
        }
        pending.values.forEach { it.expiry?.cancel(); it.response.completeExceptionally(error); it.signals?.close(error) }
        pending.clear()
        scope.launch {
            val self = currentCoroutineContext()[Job]
            val children = owner.children.filter { it !== self }.toList()
            children.forEach { it.cancel() }
            children.joinAll()
            inbound.entries.toList().forEach { (id, state) -> finishInbound(id, state) }
            try { onClosed(error) } finally { stopped.complete(Unit); owner.cancel() }
        }
    }

    suspend fun awaitClosed() { stopped.await() }

    private fun ensureConnected() {
        failure?.let { throw it }
        if (!connected) throw PluginProcessException("PLUGIN_IPC_NOT_CONNECTED", "IPC channel is not connected")
    }

    private fun makeFrame(type: BinaryFrameType, id: UInt, meta: JsonObject, payload: ByteArray = BinaryFrame.EMPTY_BYTES) =
        BinaryFrame(type, id, PluginBinaryCodec.encodeMeta(meta), payload)

    private fun string(meta: JsonObject, key: String): String = (meta[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it.isNotBlank() && it.length <= 128 } ?: invalid()

    private fun flag(meta: JsonObject, key: String): Boolean {
        val value = meta[key] ?: return false
        val primitive = value as? JsonPrimitive ?: invalid()
        return primitive.takeUnless { it.isString }?.booleanOrNull ?: invalid()
    }

    private fun remoteError(meta: JsonObject): PluginProcessException = PluginProcessException(
        pluginPeerErrorCode((meta["code"] as? JsonPrimitive)?.content), "Plugin IPC returned an error")
    private fun invalid(): Nothing = throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC message is invalid")
    private fun limit(): Nothing = throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "IPC message exceeds the byte limit")
    private fun inputLimit(): Nothing = throw PluginProcessException("PLUGIN_INPUT_LIMIT", "IPC input exceeds the byte limit")
}
