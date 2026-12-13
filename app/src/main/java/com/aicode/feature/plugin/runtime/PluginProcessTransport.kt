package com.aicode.feature.plugin.runtime

import com.aicode.feature.plugin.domain.PluginJson
import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal class PluginProcessTransport(
    private val processFactory: suspend () -> Process,
    private val checkStart: () -> Unit = {},
    private val hostBudget: PluginRequestBudget = PluginRequestBudget(PLUGIN_MAX_HOST_REQUESTS),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onClosed: () -> Unit = {},
    private val ipcConfig: PluginIpcConfig? = null,
    private val resident: Boolean = false,
    private val verifyLauncher: (InputStream) -> Unit = {},
    private val onCleanup: (LocalRuntimeCleanup) -> Unit = {}
) : AutoCloseable, PluginOwnedProcess {
    private class AuthorityLease(
        val context: PluginRuntimeContext,
        val hostRequest: suspend (String, JsonObject) -> JsonElement,
        val job: Job
    ) {
        var requests = 0
        var retained = 0
        var runningCallbacks = 0
        var idleReferences = 0
    }
    private class Invocation(
        val context: PluginRuntimeContext,
        val hostRequest: suspend (String, JsonObject) -> JsonElement,
        val job: Job,
        val lease: AuthorityLease
    )

    private val lock = Any()
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)
    private val invocationMutex = Mutex()
    private val writeMutex = Mutex()
    private val nextId = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val timedOutIds = mutableSetOf<Long>()
    private val peerIds = ConcurrentHashMap.newKeySet<String>()
    private var callbacksQuarantined = false
    private var writingCallback = false
    private enum class Protocol { NEGOTIATING, STDIO, BINARY }
    private class CapturedInvocation(val lease: AuthorityLease?, val idle: Boolean)
    private val outputBudget = PluginOutputBudget()
    private val inputBudget = PluginOutputBudget(PLUGIN_MAX_INPUT_BYTES, "PLUGIN_INPUT_LIMIT")
    private val announced = CompletableDeferred<Unit>()
    private var protocol = if (ipcConfig == null) Protocol.STDIO else Protocol.NEGOTIATING
    private var announcementSeen = false
    private var binary: PluginBinaryChannel? = null
    private val stopped = CompletableDeferred<LocalRuntimeCleanup>()
    @Volatile private var disposalResult = LocalRuntimeCleanup.VERIFIED
    private var startup: kotlinx.coroutines.Deferred<Unit>? = null
    private var process: Process? = null
    private val active = linkedSetOf<Invocation>()
    private val authorities = mutableSetOf<AuthorityLease>()
    private var idle: Invocation? = null
    private var authority: Any? = null
    private var closeWhenIdle = false
    @Volatile private var failure: PluginProcessException? = null

    val isClosed: Boolean get() = failure != null
    val hasLiveCallbacks: Boolean get() = synchronized(lock) { authorities.any { it.runningCallbacks > 0 } }

    fun tryKeepAlive(): Boolean = synchronized(lock) {
        if (failure != null) return false
        closeWhenIdle = false
        true
    }

    fun closeWhenQuiescent() {
        synchronized(lock) { closeWhenIdle = true }
        close(PluginProcessException("PLUGIN_CLOSED", "Plugin process became idle"), onlyIfIdle = true)
    }

    suspend fun request(
        method: String,
        params: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        timeoutMs: Long
    ): JsonElement = withInvocation(context, hostRequest, timeoutMs) { invocation, channel, remaining ->
        if (channel != null) decodeBinaryResult(channel.request(method, params, timeoutMs = remaining) { checkInvocation(invocation) })
        else {
            val id = nextId.incrementAndGet()
            val response = CompletableDeferred<JsonElement>()
            synchronized(lock) {
                failure?.let { throw it }
                pending[id] = response
            }
            try {
                var sent = false
                val result = withTimeoutOrNull(remaining) {
                    writeLine(buildJsonObject {
                        put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params)
                    }, invocation)
                    sent = true
                    response.await()
                }
                if (result != null) return@withInvocation result
                currentCoroutineContext().ensureActive()
                val isolated = sent && quarantineTimedOutRequest {
                    timedOutIds.size < PLUGIN_MAX_INVOCATIONS && pending.remove(id, response) && timedOutIds.add(id)
                }
                if (isolated) throw IsolatedPluginTimeout()
                throw PluginProcessException("PLUGIN_TIMEOUT", "Plugin invocation timed out")
            } finally { pending.remove(id, response) }
        }
    }

    suspend fun requestBinary(
        method: String,
        params: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        timeoutMs: Long,
        payload: ByteArray = BinaryFrame.EMPTY_BYTES
    ): BinaryResult = withInvocation(context, hostRequest, timeoutMs) { invocation, channel, remaining ->
        requireBinary(channel).request(method, params, payload, remaining) { checkInvocation(invocation) }
    }

    fun requestStream(
        method: String,
        params: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        timeoutMs: Long,
        payload: ByteArray = BinaryFrame.EMPTY_BYTES
    ): Flow<BinaryStreamChunk> = flow {
        withInvocation(context, hostRequest, timeoutMs) { invocation, channel, remaining ->
            coroutineScope {
                val collector = requireNotNull(currentCoroutineContext()[Job])
                val registration = invocation.job.invokeOnCompletion {
                    collector.cancel(CancellationException("Plugin invocation closed").also { it.initCause(failure) })
                }
                try {
                    requireBinary(channel).openStream(method, params, payload, remaining) { checkInvocation(invocation) }.collect { chunk ->
                        checkInvocation(invocation)
                        emit(chunk)
                        checkInvocation(invocation)
                    }
                } finally { registration.dispose() }
            }
        }
    }

    suspend fun uploadBinary(
        method: String,
        params: JsonObject,
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        timeoutMs: Long,
        payload: Flow<ByteArray>
    ): BinaryResult = withInvocation(context, hostRequest, timeoutMs) { invocation, channel, remaining ->
        requireBinary(channel).upload(method, params, flow {
            payload.collect { bytes ->
                checkInvocation(invocation)
                emit(bytes)
                checkInvocation(invocation)
            }
        }, remaining) { checkInvocation(invocation) }
    }

    private fun requireBinary(channel: PluginBinaryChannel?): PluginBinaryChannel = channel
        ?: throw PluginRequestNotSentException()

    private suspend fun <T> withInvocation(
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        timeoutMs: Long,
        block: suspend (Invocation, PluginBinaryChannel?, Long) -> T
    ): T {
        try {
            if (synchronized(lock) { protocol == Protocol.BINARY }) {
                return executeInvocation(context, hostRequest, timeoutMs, block)
            }
            return invocationMutex.withLock { executeInvocation(context, hostRequest, timeoutMs, block) }
        } catch (cancelled: CancellationException) {
            if (resident || cancelled is TimeoutCancellationException) {
                close(PluginProcessException("PLUGIN_CANCELLED", "Plugin invocation was cancelled"))
            }
            throw cancelled
        }
    }

    private suspend fun <T> executeInvocation(
        context: PluginRuntimeContext,
        hostRequest: suspend (String, JsonObject) -> JsonElement,
        timeoutMs: Long,
        block: suspend (Invocation, PluginBinaryChannel?, Long) -> T
    ): T {
        require(timeoutMs in 1..120_000L)
        currentCoroutineContext().ensureActive()
        try {
            context.checkCurrent()
        } catch (error: Exception) {
            close(error as? PluginProcessException ?: PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "Plugin invocation context ended"))
            throw error
        }
        var previousIdle: Invocation? = null
        val invocation = synchronized(lock) {
            failure?.let { throw it }
            if (authority != null && authority !== context.authorityIdentity ||
                authorities.any { it.job.isActive && (it.requests > 0 || it.runningCallbacks > 0) && !it.context.sharesInvocation(context) }) {
                val error = PluginProcessException("PLUGIN_CONTEXT_MISMATCH", "Plugin process belongs to another invocation authority")
                close(error)
                throw error
            }
            authority = context.authorityIdentity
            previousIdle = idle
            idle = null
            val lease = active.firstOrNull()?.lease ?: authorities.firstOrNull {
                protocol == Protocol.BINARY && it.job.isActive && it.runningCallbacks > 0 && it.context.sharesInvocation(context)
            } ?: AuthorityLease(context, hostRequest, SupervisorJob(owner)).also { authorities.add(it) }
            lease.requests++
            Invocation(context, hostRequest, SupervisorJob(lease.job), lease).also { active.add(it) }
        }
        var completed = false
        var notSent = false
        try {
            val start = System.nanoTime()
            var channel: PluginBinaryChannel? = null
            val ready = withTimeoutOrNull(timeoutMs) {
                ensureStarted()
                checkInvocation(invocation)
                channel = selectProtocol(invocation)
                true
            }
            currentCoroutineContext().ensureActive()
            val remaining = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            if (ready != true || remaining <= 0) throw PluginProcessException("PLUGIN_TIMEOUT", "Plugin startup timed out")
            return block(invocation, channel, remaining).also {
                currentCoroutineContext().ensureActive()
                checkInvocation(invocation)
                completed = true
            }
        } catch (proof: PluginRequestNotSentException) {
            notSent = true
            throw proof
        } catch (isolated: IsolatedPluginTimeout) {
            if (!synchronized(lock) { resident && callbacksQuarantined && failure == null && binary?.isConnected != false }) {
                close(PluginProcessException("PLUGIN_TIMEOUT", "Plugin invocation timed out"))
            }
            currentCoroutineContext().ensureActive()
            throw failure ?: isolated
        } catch (cancelled: CancellationException) {
            if (cancelled is TimeoutCancellationException || !canIsolateCancellation(invocation)) {
                close(PluginProcessException("PLUGIN_CANCELLED", "Plugin invocation was cancelled"))
            }
            (cancelled.cause as? PluginProcessException)?.takeUnless { it.code == "PLUGIN_CANCELLED" }?.let { throw it }
            throw cancelled
        } catch (error: Exception) {
            close(error as? PluginProcessException ?: PluginProcessException("PLUGIN_WRITE_FAILED", "Plugin stream failed"))
            throw error
        } finally {
            synchronized(lock) {
                if (active.remove(invocation)) {
                    if (notSent && failure == null && idle == null && !callbacksQuarantined) idle = previousIdle
                    else if (completed && failure == null && !callbacksQuarantined) {
                        val candidate = if (context.allowIdleCallbacks) retainIdle(invocation)
                            else previousIdle?.takeIf { it.job.isActive && runCatching { it.context.checkCurrent() }.isSuccess }
                        if (candidate != null) {
                            if (idle !== candidate) idle?.job?.cancel()
                            idle = candidate
                        }
                    }
                    if (idle !== previousIdle) previousIdle?.job?.cancel()
                }
                invocation.job.cancel()
                check(--invocation.lease.requests >= 0)
                releaseAuthority(invocation.lease)
            }
        }
    }

    private fun retainIdle(invocation: Invocation): Invocation {
        val lease = invocation.lease
        lease.idleReferences++
        return Invocation(invocation.context, invocation.hostRequest, SupervisorJob(lease.job), lease).also { retained ->
            retained.job.invokeOnCompletion {
                synchronized(lock) { check(--lease.idleReferences >= 0); releaseAuthority(lease) }
            }
        }
    }

    private fun releaseAuthority(lease: AuthorityLease) {
        if (lease.requests == 0 && lease.runningCallbacks == 0 && lease.idleReferences == 0) {
            lease.job.cancel()
            if (lease.retained == 0) authorities.remove(lease)
        }
        if (closeWhenIdle) scope.launch {
            close(PluginProcessException("PLUGIN_CLOSED", "Plugin process became idle"), onlyIfIdle = true)
        }
    }

    private fun checkAuthority(lease: AuthorityLease) {
        lease.job.ensureActive()
        if (synchronized(lock) { lease !in authorities }) throw CancellationException("Plugin invocation authority ended")
        lease.context.checkCurrent()
    }

    private fun quarantineTimedOutRequest(detach: () -> Boolean = { true }): Boolean {
        if (!resident) return false
        val contexts = synchronized(lock) {
            callbacksQuarantined = true
            if (failure != null || closeWhenIdle || process?.isAlive != true || active.isEmpty() ||
                writingCallback || peerIds.isNotEmpty() || authorities.any { it.runningCallbacks > 0 } || !detach()) return false
            idle?.job?.cancel()
            idle = null
            active.map { it.context }
        }
        checkStart()
        ipcConfig?.checkCurrent?.invoke()
        contexts.forEach { it.checkCurrent() }
        return !isClosed
    }

    private fun canIsolateCancellation(invocation: Invocation? = null): Boolean = synchronized(lock) {
        !resident && failure == null && protocol == Protocol.BINARY && binary?.isConnected == true &&
            (active.count { it !== invocation } > (if (invocation == null) 1 else 0) || authorities.any { it.runningCallbacks > 0 }) &&
            active.all { runCatching { it.context.checkCurrent() }.isSuccess } &&
            authorities.filter { it.runningCallbacks > 0 }.all { runCatching { it.context.checkCurrent() }.isSuccess }
    }

    private fun captureBinaryInvocation(): CapturedInvocation = synchronized(lock) {
        if (callbacksQuarantined) return@synchronized CapturedInvocation(null, false)
        val running = authorities.firstOrNull { it.job.isActive && it.runningCallbacks > 0 }
        val lease = active.firstOrNull()?.lease ?: running ?: idle?.lease
        lease?.let { it.retained++ }
        CapturedInvocation(lease, active.isEmpty() && running == null)
    }

    private fun releaseBinaryInvocation(snapshot: Any?) {
        (snapshot as? CapturedInvocation)?.lease?.let { lease ->
            synchronized(lock) { check(--lease.retained >= 0); releaseAuthority(lease) }
        }
    }

    private fun handleAnnouncement(params: JsonObject) {
        val config = ipcConfig ?: throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC was not configured for this process")
        if (params.keys != setOf("socket") || params["socket"] != JsonPrimitive(config.containerSocketPath)) {
            throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC announcement does not match this generation")
        }
        synchronized(lock) {
            failure?.let { throw it }
            if (announcementSeen) throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC announcement is duplicated")
            announcementSeen = true
            if (protocol == Protocol.NEGOTIATING) protocol = Protocol.BINARY
        }
        announced.complete(Unit)
    }

    private suspend fun selectProtocol(invocation: Invocation): PluginBinaryChannel? {
        val config = ipcConfig ?: return null
        if (synchronized(lock) { protocol == Protocol.NEGOTIATING }) {
            withTimeoutOrNull(config.announcementTimeoutMs) { announced.await() }
        }
        val selected = synchronized(lock) {
            failure?.let { throw it }
            if (protocol == Protocol.NEGOTIATING) protocol = Protocol.STDIO
            protocol
        }
        if (selected == Protocol.STDIO) return null
        checkInvocation(invocation)
        config.checkCurrent()
        val channel = synchronized(lock) {
            failure?.let { throw it }
            binary ?: PluginBinaryChannel(
                connector = config.connector,
                ipcToken = config.token,
                captureInvocation = ::captureBinaryInvocation,
                releaseInvocation = ::releaseBinaryInvocation,
                retainCancelledRequest = { canIsolateCancellation() },
                retainTimedOutRequest = { quarantineTimedOutRequest() },
                prepareRequest = ::prepareBinaryHostRequest,
                onEvent = { snapshot, _, _, raw ->
                    if (raw.isNotEmpty()) throw PluginProcessException("BINARY_PAYLOAD_UNSUPPORTED", "JSON notifications do not accept raw payloads")
                    (snapshot as? CapturedInvocation)?.lease?.let(::checkAuthority)
                },
                checkCurrent = { checkStart(); config.checkCurrent() },
                onClosed = { close(it) },
                outputBudget = outputBudget,
                inputBudget = inputBudget
            ).also { binary = it }
        }
        channel.connect()
        checkInvocation(invocation)
        return channel
    }

    private fun prepareBinaryHostRequest(snapshot: Any?, method: String, params: JsonObject): BinaryHostRequest {
        val captured = snapshot as? CapturedInvocation
        val lease = captured?.lease?.takeUnless { captured.idle && method.removePrefix("host.") !in IDLE_METHODS }
        if (lease == null) return BinaryHostRequest({}, {
            throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "Plugin invocation context is required")
        })
        checkAuthority(lease)
        if (!hostBudget.acquire()) throw PluginProcessException("PLUGIN_HOST_BUSY", "Plugin host request limit reached")
        synchronized(lock) { lease.retained++ }
        var running = false
        return BinaryHostRequest(
            checkCurrent = { checkAuthority(lease) },
            invoke = { raw ->
                synchronized(lock) {
                    checkAuthority(lease)
                    lease.runningCallbacks++
                    running = true
                }
                if (raw.isNotEmpty()) throw PluginProcessException("BINARY_PAYLOAD_UNSUPPORTED", "JSON host APIs do not accept raw payloads")
                val callback = requireNotNull(currentCoroutineContext()[Job])
                val registration = lease.job.invokeOnCompletion { callback.cancel() }
                try {
                    val result = lease.hostRequest(method, params)
                    checkAuthority(lease)
                    val meta = buildJsonObject { put("result", result) }
                    val bytes = meta.toString().toByteArray(Charsets.UTF_8)
                    if (bytes.size > PLUGIN_MAX_LINE_BYTES) {
                        throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "Plugin RPC result exceeds the byte limit")
                    }
                    if (bytes.size <= PluginBinaryCodec.DEFAULT_CHUNK_BYTES) BinaryResult(meta)
                    else BinaryResult(buildJsonObject { put("encoding", "json") }, result.toString().toByteArray(Charsets.UTF_8))
                } finally { registration.dispose() }
            },
            release = {
                hostBudget.release()
                synchronized(lock) {
                    if (running) check(--lease.runningCallbacks >= 0)
                    check(--lease.retained >= 0)
                    releaseAuthority(lease)
                }
            }
        )
    }

    private fun decodeBinaryResult(result: BinaryResult): JsonElement {
        if (PluginBinaryCodec.encodeMeta(result.meta).size.toLong() + result.payload.size > PLUGIN_MAX_LINE_BYTES) {
            throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "Plugin JSON result exceeds the byte limit")
        }
        if (result.meta.containsKey("result")) {
            if (result.payload.isNotEmpty()) throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC response contains incompatible result fields")
            return result.meta.getValue("result")
        }
        if (result.meta["encoding"] == JsonPrimitive("json") && result.payload.isNotEmpty()) {
            return try { PluginJson.parse(PluginBinaryCodec.decodeUtf8(result.payload)) }
            catch (error: PluginProcessException) { throw error }
            catch (_: Exception) { throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC JSON result is invalid") }
        }
        if (result.payload.isNotEmpty()) throw PluginProcessException("BINARY_PAYLOAD_UNSUPPORTED", "JSON invocation does not accept a raw result")
        return result.meta.takeIf { it.isNotEmpty() } ?: JsonNull
    }

    private suspend fun ensureStarted() {
        val task = synchronized(lock) {
            failure?.let { throw it }
            startup ?: scope.async<Unit> {
                var acquired: Process? = null
                try {
                    checkStart()
                    val target = processFactory()
                    acquired = target
                    checkStart()
                    synchronized(lock) {
                        failure?.let { throw it }
                        owner.ensureActive()
                        process = target
                        acquired = null
                        scope.launch { drainStderr(target) }
                    }
                    val stdout = target.inputStream
                    verifyLauncher(stdout)
                    owner.ensureActive()
                    scope.launch { readLoop(stdout) }
                } catch (cancelled: CancellationException) {
                    close(PluginProcessException("PLUGIN_CANCELLED", "Plugin process start was cancelled"))
                    throw cancelled
                } catch (error: Exception) {
                    val startupError = when (error) {
                        is PluginProcessException -> error
                        is ContainerNotInitializedException -> PluginProcessException(ContainerNotInitializedException.CODE, requireNotNull(error.message))
                        else -> PluginProcessException("PLUGIN_START_FAILED", "Plugin process could not start")
                    }
                    close(startupError)
                    throw failure ?: startupError
                } finally {
                    acquired?.let { withContext(NonCancellable) { disposeProcess(it) } }
                }
            }.also { startup = it }
        }
        task.await()
        failure?.let { throw it }
    }

    private suspend fun writeLine(value: JsonObject, invocation: Invocation? = null) {
        val bytes = (value.toString() + "\n").toByteArray(Charsets.UTF_8)
        if (bytes.size > PLUGIN_MAX_LINE_BYTES + 1) {
            throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "Plugin RPC result exceeds the byte limit")
        }
        scope.async {
            writeMutex.withLock {
                invocation?.let(::checkInvocation)
                val callback = !value.containsKey("method")
                val target = synchronized(lock) {
                    failure?.let { throw it }
                    if (callback) {
                        checkCallbacksAllowed()
                        writingCallback = true
                    }
                    process ?: throw PluginProcessException("PLUGIN_NOT_STARTED", "Plugin process is not started")
                }
                try {
                    inputBudget.consume(bytes.size)
                    target.outputStream.write(bytes)
                    target.outputStream.flush()
                    invocation?.let(::checkInvocation)
                } finally {
                    if (callback) synchronized(lock) { writingCallback = false }
                }
            }
        }.await()
    }

    private suspend fun readLoop(stdout: InputStream) {
        try {
            var chunkOwner: Invocation? = null
            val reader = PluginBoundedLineReader(stdout, checkCurrent = {
                synchronized(lock) { active.firstOrNull() ?: idle }?.let { checkInvocation(it) }
            }, onBytes = { count ->
                chunkOwner = synchronized(lock) { active.firstOrNull() ?: idle }
                outputBudget.consume(count)
            })
            while (true) {
                currentCoroutineContext().ensureActive()
                // A buffered or partial callback must not acquire the next action's authority.
                var lineOwner: Invocation? = null
                val line = reader.readLine { lineOwner = chunkOwner } ?: break
                if (line.isBlank()) continue
                val value = try { PluginJson.parse(line) as? JsonObject } catch (_: Exception) { null }
                    ?: throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin stdout is not a JSON-RPC object")
                if ((value["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull != "2.0") {
                    throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin JSON-RPC version is invalid")
                }
                val method = (value["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val id = value["id"]
                if (value.containsKey("method")) {
                    if (method.isNullOrBlank() || method.length > 128) {
                        throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin RPC method is invalid")
                    }
                    if (value.keys.any { it !in setOf("jsonrpc", "id", "method", "params") }) {
                        throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin RPC request contains incompatible fields")
                    }
                    val params = parameters(value)
                    if (method == "ipc.ready") {
                        if (id != null) throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC announcement must be a notification")
                        handleAnnouncement(params)
                    } else if (id != null) {
                        if (synchronized(lock) { protocol == Protocol.BINARY }) {
                            throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC callbacks must use the authenticated channel")
                        }
                        handlePeerRequest(id, method, params, lineOwner)
                    }
                } else if (id != null) {
                    if (synchronized(lock) { protocol == Protocol.BINARY }) {
                        throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC responses must use the authenticated channel")
                    }
                    handleResponse(id, value)
                } else {
                    throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin RPC message has no method or id")
                }
            }
            close(PluginProcessException("PLUGIN_EXITED", "Plugin stdout closed"))
        } catch (error: Exception) {
            close(error as? PluginProcessException ?: PluginProcessException("PLUGIN_STREAM_FAILED", "Plugin stdout failed"))
        }
    }

    private fun parameters(value: JsonObject): JsonObject {
        val params = value["params"] ?: return JsonObject(emptyMap())
        return params as? JsonObject ?: throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin RPC parameters must be an object")
    }

    private fun handleResponse(id: JsonElement, value: JsonObject) {
        val number = (id as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin response id is invalid")
        if (value.keys.any { it !in setOf("jsonrpc", "id", "result", "error") }) {
            throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin RPC response contains incompatible fields")
        }
        val error = value["error"]
        if (value.containsKey("result") == (error != null) || error != null && error !is JsonObject) {
            throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin response must contain a result or error")
        }
        val response = synchronized(lock) {
            if (timedOutIds.remove(number)) return
            pending.remove(number) ?: throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin response id is unknown")
        }
        if (error is JsonObject) {
            val code = pluginPeerErrorCode((error["code"] as? JsonPrimitive)?.contentOrNull)
            response.completeExceptionally(PluginProcessException(code, "Plugin RPC returned an error"))
        } else response.complete(value.getValue("result"))
    }

    private fun checkCallbacksAllowed() {
        if (callbacksQuarantined) throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "Plugin callbacks were isolated after timeout")
    }

    private suspend fun handlePeerRequest(id: JsonElement, method: String, params: JsonObject, receivedBy: Invocation?) {
        val primitive = id as? JsonPrimitive
        if (primitive == null || id == JsonNull || (!primitive.isString && primitive.longOrNull == null) || id.toString().length > 128) {
            throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin host request id is invalid")
        }
        val peerKey = id.toString()
        val invocation = synchronized(lock) {
            failure?.let { throw it }
            checkCallbacksAllowed()
            if (!peerIds.add(peerKey)) throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin host request id is duplicated")
            val current = active.firstOrNull() ?: idle?.takeIf { method.removePrefix("host.") in IDLE_METHODS }
            current?.takeIf { it === receivedBy }
        }
        if (invocation == null) {
            try { replyError(id, "PLUGIN_CONTEXT_REQUIRED") } finally { peerIds.remove(peerKey) }
            return
        }
        if (!hostBudget.acquire()) {
            peerIds.remove(peerKey)
            throw PluginProcessException("PLUGIN_HOST_BUSY", "Plugin host request limit reached")
        }
        val child = CoroutineScope(scope.coroutineContext + invocation.job).launch {
            try {
                checkInvocation(invocation)
                synchronized(lock) { checkCallbacksAllowed() }
                val result = invocation.hostRequest(method, params)
                checkInvocation(invocation)
                writeLine(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", result)
                }, invocation)
            } catch (cancelled: CancellationException) {
                if (synchronized(lock) { invocation in active || idle === invocation }) {
                    close(PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "Plugin invocation context is no longer current"))
                }
            } catch (error: Exception) {
                if (synchronized(lock) { invocation in active || idle === invocation } && !isClosed) {
                    try {
                        val code = when (error) {
                            is PluginProcessException -> error.code
                            is PluginHostException -> error.code
                            is ContainerNotInitializedException -> ContainerNotInitializedException.CODE
                            else -> "HOST_ERROR"
                        }
                        replyError(id, code, invocation)
                    } catch (_: Exception) {
                        close(PluginProcessException("PLUGIN_WRITE_FAILED", "Plugin host response could not be written"))
                    }
                }
            }
        }
        child.invokeOnCompletion {
            peerIds.remove(peerKey)
            hostBudget.release()
        }
    }

    private suspend fun replyError(id: JsonElement, code: String, invocation: Invocation? = null) {
        writeLine(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject {
                put("code", code.take(64))
                put("message", "Plugin host request failed")
            })
        }, invocation)
    }

    private fun checkInvocation(invocation: Invocation) {
        invocation.job.ensureActive()
        if (synchronized(lock) { invocation !in active && idle !== invocation }) throw CancellationException("Plugin invocation ended")
        invocation.context.checkCurrent()
    }

    private suspend fun drainStderr(target: Process) {
        try {
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = target.errorStream.read(buffer)
                if (count < 0) break
                if (count == 0) throw PluginProcessException("PLUGIN_STREAM_STALLED", "Plugin stderr made no progress")
                total += count
                if (total > PLUGIN_MAX_STDERR_BYTES) throw PluginProcessException("PLUGIN_STDERR_LIMIT", "Plugin stderr exceeded the byte limit")
            }
        } catch (error: Exception) {
            if (!isClosed) close(error as? PluginProcessException ?: PluginProcessException("PLUGIN_STREAM_FAILED", "Plugin stderr failed"))
        }
    }

    override fun close() = close(PluginProcessException("PLUGIN_CLOSED", "Plugin process closed"))

    internal fun close(error: PluginProcessException, onlyIfIdle: Boolean = false) {
        synchronized(lock) {
            if (failure != null || onlyIfIdle && (!closeWhenIdle || active.isNotEmpty() || authorities.any { it.runningCallbacks > 0 })) return
            failure = error
            active.clear()
            timedOutIds.clear()
            idle = null
        }
        announced.completeExceptionally(error)
        synchronized(lock) { binary }?.close(error)
        pending.entries.forEach { (id, response) -> if (pending.remove(id, response)) response.completeExceptionally(error) }
        scope.launch {
            val self = currentCoroutineContext()[Job]
            val children = owner.children.filter { it !== self }.toList()
            children.forEach { it.cancel() }
            synchronized(lock) { process }?.let { disposeProcess(it) }
            children.joinAll()
            synchronized(lock) { binary }?.awaitClosed()
            if (ipcConfig != null && !runCatching { ipcConfig.cleanup() }.getOrDefault(false)) {
                disposalResult = LocalRuntimeCleanup.UNKNOWN
            }
            synchronized(lock) { process = null; binary = null }
            try { onCleanup(disposalResult) } finally {
                try { onClosed() } finally { stopped.complete(disposalResult); owner.cancel() }
            }
        }
    }

    override suspend fun awaitClosed(): LocalRuntimeCleanup = stopped.await()

    private companion object {
        val IDLE_METHODS = setOf("sessionSource.setSessions", "sessionSource.setLoading", "sessionSource.setError",
            "sessionSource.setThinking", "sessionSource.setMessages", "sessionSource.pushEvent", "app.info", "app.isForeground",
            "log", "secrets.get", "secrets.set", "secrets.delete", "secrets.list")
    }

    private suspend fun disposeProcess(target: Process) {
        if (target is LocalRuntimeProcess) {
            runCatching { target.stop() }
            val result = runCatching { withTimeoutOrNull(10_000L) { target.awaitCleanup() } }.getOrNull()
            if (result != LocalRuntimeCleanup.VERIFIED) disposalResult = LocalRuntimeCleanup.UNKNOWN
            runCatching { target.outputStream.close() }
            runCatching { target.inputStream.close() }
            runCatching { target.errorStream.close() }
            return
        }
        runCatching { target.destroy() }
        runCatching { if (target.isAlive) target.destroyForcibly() }
        runCatching { target.outputStream.close() }
        runCatching { target.inputStream.close() }
        runCatching { target.errorStream.close() }
        while (runCatching { target.isAlive }.getOrDefault(false)) {
            runCatching { target.waitFor(250, TimeUnit.MILLISECONDS) }
            if (runCatching { target.isAlive }.getOrDefault(false)) delay(250)
        }
    }

}

internal class PluginBoundedLineReader(
    private val input: InputStream,
    private val maxLineBytes: Int = PLUGIN_MAX_LINE_BYTES,
    private val maxTotalBytes: Long = PLUGIN_MAX_OUTPUT_BYTES,
    private val checkCurrent: () -> Unit = {},
    private val onBytes: (Int) -> Unit = {}
) {
    private val chunk = ByteArray(8192)
    private var position = 0
    private var length = 0
    private var total = 0L

    fun readLine(onStart: () -> Unit = {}): String? {
        val output = ByteArrayOutputStream(minOf(maxLineBytes, 8192))
        while (true) {
            if (position == length) {
                checkCurrent()
                length = input.read(chunk)
                checkCurrent()
                position = 0
                if (length < 0) {
                    if (output.size() != 0) throw PluginProcessException("PLUGIN_RPC_TRUNCATED", "Plugin stdout ended inside a line")
                    return null
                }
                if (length == 0) throw PluginProcessException("PLUGIN_STREAM_STALLED", "Plugin stdout made no progress")
                onBytes(length)
                total += length
                if (total > maxTotalBytes) throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "Plugin stdout exceeded the byte limit")
            }
            if (output.size() == 0) onStart()
            val value = chunk[position++].toInt() and 0xff
            if (value == '\n'.code) {
                val bytes = output.toByteArray()
                val size = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return try {
                    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, 0, size)).toString()
                } catch (_: Exception) {
                    throw PluginProcessException("PLUGIN_RPC_INVALID", "Plugin stdout is not valid UTF-8")
                }
            }
            if (output.size() >= maxLineBytes) throw PluginProcessException("PLUGIN_LINE_LIMIT", "Plugin stdout line exceeded the byte limit")
            output.write(value)
        }
    }
}
