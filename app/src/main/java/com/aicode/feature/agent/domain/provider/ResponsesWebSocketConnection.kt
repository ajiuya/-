package com.aicode.feature.agent.domain.provider

import com.aicode.core.net.LoopbackProxy
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import retrofit2.HttpException

internal class ResponsesWebSocketIdentity(
    val url: String,
    val key: String,
    val model: String,
    val sessionId: String?,
    val headers: Map<String, String>,
    val proxyRouteIdentity: LoopbackProxy?
) {
    fun matches(other: ResponsesWebSocketIdentity): Boolean =
        url == other.url && key == other.key && model == other.model &&
            sessionId == other.sessionId && headers == other.headers &&
            proxyRouteIdentity === other.proxyRouteIdentity
}

internal class ResponsesWebSocketConnection(private val client: OkHttpClient) {
    internal class Session(val identity: ResponsesWebSocketIdentity) {
        val opened = CompletableDeferred<Unit>()
        val events = Channel<String>(32)
        var socket: WebSocket? = null
        var queuedChars = 0
        var active = true
        var inFlight = false
        var sent = false
        var allowConfirmedTerminal = false
        var responseId: String? = null
        var confirmedInput: JsonArray? = null
    }

    private val lock = Any()
    private val requests = Mutex()
    private val gson = Gson()
    private var current: Session? = null
    private var pending: Session? = null

    suspend fun <T> withRequest(block: suspend () -> T): T = requests.withLock { block() }

    suspend fun open(identity: ResponsesWebSocketIdentity): Session {
        val session = synchronized(lock) {
            current?.takeIf { it.active && it.identity.matches(identity) } ?: run {
                clearLocked()
                Session(identity).also { next ->
                    current = next
                    val beta = identity.headers["openai-beta"].orEmpty().split(',')
                        .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("responses_websockets=", ignoreCase = true) }
                        .plus("responses_websockets=2026-02-06").joinToString(", ")
                    val request = Request.Builder().url(identity.url)
                        .header("Authorization", "Bearer ${identity.key}")
                        .apply { identity.headers.forEach { (name, value) -> header(name, value) } }
                        .header("OpenAI-Beta", beta)
                        .build()
                    try {
                        next.socket = client.newWebSocket(request, listener(next))
                        if (!next.active) next.socket?.cancel()
                    } catch (error: Throwable) {
                        failLocked(next, error)
                        throw error
                    }
                }
            }
        }
        session.opened.await()
        return session
    }

    fun send(
        session: Session,
        request: Map<String, Any?>,
        hooksActive: () -> Boolean,
        identityCurrent: () -> Boolean
    ): JsonArray = synchronized(lock) {
        checkActive(session)
        check(!session.inFlight)
        if (hooksActive()) throw ResponsesWebSocketHooksActiveException()
        if (!identityCurrent()) throw IOException("responses_websocket_configuration_changed")
        val payload = gson.toJsonTree(request).asJsonObject
        val fullInput = payload.getAsJsonArray("input").deepCopy()
        val confirmed = session.confirmedInput
        val previousId = session.responseId
        if (previousId != null && confirmed != null && fullInput.size() >= confirmed.size() &&
            (0 until confirmed.size()).all { fullInput[it] == confirmed[it] }
        ) {
            payload.addProperty("previous_response_id", previousId)
            payload.add("input", JsonArray().apply {
                for (index in confirmed.size() until fullInput.size()) add(fullInput[index].deepCopy())
            })
        } else {
            session.responseId = null
            session.confirmedInput = null
            payload.remove("previous_response_id")
        }
        payload.remove("stream")
        payload.remove("background")
        payload.addProperty("type", "response.create")
        session.inFlight = true
        session.sent = true
        pending = session
        if (session.socket?.send(gson.toJson(payload)) != true) {
            throw IOException("responses_websocket_send_rejected")
        }
        fullInput
    }

    suspend fun next(session: Session): JsonObject {
        val text = session.events.receive()
        synchronized(lock) { session.queuedChars -= text.length }
        val event = try {
            val parsed = Json.parseToJsonElement(text)
            if (parsed !is kotlinx.serialization.json.JsonObject) throw ResponsesWebSocketProtocolException()
            com.google.gson.JsonParser.parseString(text).asJsonObject
        } catch (error: RuntimeException) {
            throw ResponsesWebSocketProtocolException()
        }
        val type = event.get("type")
        if (type == null || !type.isJsonPrimitive || !type.asJsonPrimitive.isString || type.asString.isBlank()) {
            throw ResponsesWebSocketProtocolException()
        }
        return event
    }

    fun commit(session: Session, fullInput: JsonArray, responseId: String, assistant: List<Map<String, Any?>>) = synchronized(lock) {
        if (!session.inFlight || (!session.active && !session.allowConfirmedTerminal) || session.events.tryReceive().isSuccess) {
            throw ResponsesWebSocketProtocolException()
        }
        if (session.active && current === session) {
            val confirmed = fullInput.deepCopy()
            gson.toJsonTree(assistant).asJsonArray.forEach { confirmed.add(it.deepCopy()) }
            session.responseId = responseId
            session.confirmedInput = confirmed
        }
        session.inFlight = false
        session.sent = false
        if (pending === session) pending = null
    }

    fun clear() = synchronized(lock) { clearLocked() }

    fun discard(session: Session) = synchronized(lock) {
        failLocked(session, IOException("responses_websocket_discarded"))
        if (pending === session) pending = null
    }

    private fun checkActive(session: Session) {
        if (current !== session || !session.active) throw IOException("responses_websocket_closed")
    }

    private fun clearLocked() {
        current?.let { failLocked(it, IOException("responses_websocket_closed")) }
        pending?.let { failLocked(it, IOException("responses_websocket_closed")) }
        current = null
        pending = null
    }

    private fun failLocked(session: Session, error: Throwable, allowConfirmedTerminal: Boolean = false) {
        session.allowConfirmedTerminal = allowConfirmedTerminal
        session.active = false
        session.responseId = null
        session.confirmedInput = null
        session.opened.completeExceptionally(error)
        session.events.close(error)
        session.socket?.cancel()
        if (current === session) current = null
    }

    private fun listener(session: Session) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(lock) {
            if (!session.active || current !== session) webSocket.cancel()
            else session.opened.complete(Unit)
            Unit
        }

        override fun onMessage(webSocket: WebSocket, text: String) = synchronized(lock) {
            if (!session.active) return@synchronized
            if (!session.inFlight || text.length > MAX_STREAM_CHARS ||
                session.queuedChars.toLong() + text.length > MAX_STREAM_CHARS
            ) {
                failLocked(session, ResponsesWebSocketProtocolException())
            } else {
                session.queuedChars += text.length
                if (!session.events.trySend(text).isSuccess) failLocked(session, ResponsesWebSocketProtocolException())
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = synchronized(lock) {
            if (session.active) failLocked(session, ResponsesWebSocketProtocolException())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = synchronized(lock) {
            if (session.active) failLocked(session, UnexpectedStreamEndException("responses_websocket_closed_without_terminal"), allowConfirmedTerminal = true)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = synchronized(lock) {
            if (session.active) failLocked(session, UnexpectedStreamEndException("responses_websocket_closed_without_terminal"), allowConfirmedTerminal = true)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = synchronized(lock) {
            if (session.active) {
                val error = if (!session.opened.isCompleted && response != null && response.code >= 400) {
                    val raw = response.newBuilder().body(null).build()
                    HttpException(retrofit2.Response.error<Any>("".toResponseBody(), raw))
                } else IOException("responses_websocket_connection_failed", t)
                failLocked(session, error, allowConfirmedTerminal = session.opened.isCompleted)
            }
            runCatching { response?.close() }
            Unit
        }
    }
}

internal fun responsesWebSocketIdentity(
    url: String,
    key: String,
    model: String,
    sessionId: String?,
    customHeaders: Map<String, String>,
    proxyRouteIdentity: LoopbackProxy?
): ResponsesWebSocketIdentity = ResponsesWebSocketIdentity(
    url = url,
    key = key,
    model = model,
    sessionId = sessionId,
    headers = buildMap {
        customHeaders.forEach { (name, value) -> put(name.lowercase(Locale.ROOT), value) }
    },
    proxyRouteIdentity = proxyRouteIdentity
)
