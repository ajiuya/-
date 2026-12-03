package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentMessage
import com.google.gson.JsonParser
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class ResponsesWebSocketIntegrationTest {
    @Test(timeout = 12_000)
    fun upgradesRealSocketWithAuthorizationCustomHeadersAndFullPath() = runBlocking(Dispatchers.IO) {
        withAdapter(onCreate = { socket, _ -> socket.sendText(completed("resp_first")) }) { server, provider ->
            provider.baseUrl = server.url + "tenant/v1/responses?source=integration"
            provider.useFullUrl = true
            provider.customHeaders = mapOf("X-Session" to "{{SESSION_ID}}", "X-Local-Test" to "websocket")
            val chunks = provider.completeStream("system", listOf(user("hello"))).toList()

            val request = server.requests.single()
            assertEquals("GET", request.method)
            assertEquals("/tenant/v1/responses?source=integration", request.path)
            assertEquals("Bearer local-test-key", request.headers["authorization"])
            assertEquals("integration-session", request.headers["x-session"])
            assertEquals("websocket", request.headers["x-local-test"])
            assertTrue(request.headers["openai-beta"].orEmpty().split(',').map(String::trim)
                .contains("responses_websockets=2026-02-06"))
            assertEquals(1, server.handshakeCount)
            assertEquals(0, server.httpCount)
            val create = server.creates.single().payload
            assertEquals("response.create", create["type"].asString)
            assertEquals("gpt-4-turbo", create["model"].asString)
            assertFalse(create["store"].asBoolean)
            assertFalse(create.has("stream"))
            assertFalse(create.has("background"))
            assertFalse(create.has("previous_response_id"))
            assertEquals(2, create.getAsJsonArray("input").size())
            val final = chunks.filterIsInstance<AIStreamChunk.Final>().single().response
            assertEquals("done", final.content)
            assertEquals("stop", final.stopReason)
            assertEquals(7, final.inputTokens)
            assertEquals(2, final.outputTokens)
            assertEquals(3, final.cachedInputTokens)
        }
    }

    @Test(timeout = 12_000)
    fun toolRoundReusesSocketAndCommitsBeforeTakeWhileStopsAtFinal() = runBlocking(Dispatchers.IO) {
        var round = 0
        withAdapter(onCreate = { socket, _ ->
            round++
            socket.sendText(completed(if (round == 1) "resp_first" else "resp_second",
                if (round == 1) TOOL_OUTPUT else TEXT_OUTPUT))
        }) { server, provider ->
            val history = listOf(user("read the file"))
            var first: AIResponse? = null
            provider.completeStream("system", history).takeWhile { chunk ->
                if (chunk is AIStreamChunk.Final) first = chunk.response
                chunk !is AIStreamChunk.Final
            }.toList()
            val toolResponse = requireNotNull(first)
            assertEquals("tool_calls", toolResponse.stopReason)
            assertEquals("call_local", toolResponse.toolCalls.single().id)
            assertEquals("readFile", toolResponse.toolCalls.single().name)
            val nextHistory = history + AgentMessage.AssistantMessage(
                id = "assistant-local", content = toolResponse.content, toolCalls = toolResponse.toolCalls
            ) + AgentMessage.ToolResultMessage(
                id = "call_local", toolName = "readFile", result = "UI-only verbose result", modelResult = "file contents"
            )
            val second = provider.completeStream("system", nextHistory).toList()

            assertEquals("done", second.filterIsInstance<AIStreamChunk.Final>().single().response.content)
            assertEquals(1, server.handshakeCount)
            assertEquals(0, server.httpCount)
            assertEquals(2, server.creates.size)
            assertEquals(server.creates[0].connectionId, server.creates[1].connectionId)
            assertFalse(server.creates[0].payload.has("previous_response_id"))
            val create = server.creates[1].payload
            assertEquals("resp_first", create["previous_response_id"].asString)
            assertEquals(JsonParser.parseString("""[{"type":"function_call_output","call_id":"call_local","output":"file contents"}]"""),
                create["input"])
        }
    }

    @Test(timeout = 12_000)
    fun changedHistoryPrefixResendsFullInputWithoutPreviousResponseId() = runBlocking(Dispatchers.IO) {
        var round = 0
        withAdapter(onCreate = { socket, _ ->
            round++
            socket.sendText(completed(if (round == 1) "resp_first" else "resp_second"))
        }) { server, provider ->
            provider.completeStream("system", listOf(user("original"))).toList()
            val changed = listOf(
                user("edited"),
                AgentMessage.AssistantMessage(id = "assistant-local", content = "done"),
                user("next")
            )
            provider.completeStream("system", changed).toList()

            assertEquals(1, server.handshakeCount)
            assertEquals(0, server.httpCount)
            assertEquals(2, server.creates.size)
            assertEquals(server.creates[0].connectionId, server.creates[1].connectionId)
            val create = server.creates[1].payload
            assertFalse(create.has("previous_response_id"))
            assertEquals(JsonParser.parseString("""[{"role":"system","content":"system"},{"role":"user","content":"edited"},{"role":"assistant","content":[{"type":"output_text","text":"done"}]},{"role":"user","content":"next"}]"""),
                create["input"])
        }
    }

    @Test(timeout = 12_000)
    fun disconnectAfterCreateIsUnknownWithoutSseOrAutomaticReplay() = runBlocking(Dispatchers.IO) {
        withAdapter(onCreate = { socket, _ -> socket.disconnect() }) { server, provider ->
            provider.maxNetworkRetries = 3
            val chunks = mutableListOf<AIStreamChunk>()
            val error = expectUnknown { provider.completeStream("", listOf(user("hello"))).toList(chunks) }

            assertTrue(error.cause is java.io.IOException)
            assertSingleUnconfirmedCreate(server, chunks)
        }
    }

    @Test(timeout = 12_000)
    fun closeAfterPartialContentCannotPublishFinalWithoutTerminalEvent() = runBlocking(Dispatchers.IO) {
        val connection = CompletableDeferred<ResponsesWebSocketTestServer.Connection>()
        withAdapter(onCreate = { socket, _ ->
            connection.complete(socket)
            socket.sendText("""{"type":"response.created","response":{"id":"resp_partial","status":"in_progress","output":[]}}""")
            socket.sendText("""{"type":"response.output_text.delta","response_id":"resp_partial","output_index":0,"content_index":0,"delta":"partial"}""")
        }) { server, provider ->
            provider.maxNetworkRetries = 3
            val chunks = mutableListOf<AIStreamChunk>()
            expectUnknown {
                provider.completeStream("", listOf(user("hello"))).collect { chunk ->
                    chunks.add(chunk)
                    if (chunk is AIStreamChunk.TextDelta) withTimeout(2_000) { connection.await() }.sendClose()
                }
            }

            assertEquals("partial", chunks.filterIsInstance<AIStreamChunk.TextDelta>().joinToString("") { it.text })
            assertSingleUnconfirmedCreate(server, chunks)
        }
    }

    @Test(timeout = 12_000)
    fun firstContentTimeoutAfterCreateIsUnknownAndClosesSocket() = runBlocking(Dispatchers.IO) {
        val connection = CompletableDeferred<ResponsesWebSocketTestServer.Connection>()
        withAdapter(onCreate = { socket, _ ->
            connection.complete(socket)
            socket.sendText("""{"type":"response.created","response":{"id":"resp_waiting","status":"in_progress","output":[]}}""")
        }) { server, provider ->
            provider.firstByteTimeoutMs = 1_000
            provider.streamIdleTimeoutMs = 0
            provider.maxNetworkRetries = 3
            val chunks = mutableListOf<AIStreamChunk>()
            val error = expectUnknown { provider.completeStream("", listOf(user("hello"))).toList(chunks) }

            assertTrue(error.cause is FirstContentTimeoutException)
            assertEquals(1_000L, (error.cause as FirstContentTimeoutException).timeoutMs)
            assertTrue(withTimeout(2_000) { connection.await() }.awaitDisconnected())
            assertTrue(chunks.filterIsInstance<AIStreamChunk.TextDelta>().isEmpty())
            assertSingleUnconfirmedCreate(server, chunks)
        }
    }

    @Test(timeout = 12_000)
    fun cancellingCollectorClosesRealSocketWithoutFinalOrReplay() = runBlocking(Dispatchers.IO) {
        val connection = CompletableDeferred<ResponsesWebSocketTestServer.Connection>()
        withAdapter(onCreate = { socket, _ ->
            connection.complete(socket)
            socket.sendText("""{"type":"response.output_text.delta","response_id":"resp_cancelled","output_index":0,"content_index":0,"delta":"partial"}""")
        }) { server, provider ->
            val chunks = CopyOnWriteArrayList<AIStreamChunk>()
            val receivedText = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.IO) {
                provider.completeStream("", listOf(user("hello"))).collect { chunk ->
                    chunks.add(chunk)
                    if (chunk is AIStreamChunk.TextDelta) receivedText.complete(Unit)
                }
            }
            try {
                withTimeout(2_000) { receivedText.await() }
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                assertTrue(withTimeout(2_000) { connection.await() }.awaitDisconnected())
                assertSingleUnconfirmedCreate(server, chunks)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 12_000)
    fun activeHttpHooksUseRealSseBeforeAnyWebSocketHandshake() = runBlocking(Dispatchers.IO) {
        withAdapter(onCreate = { _, _ -> error("Active hooks must not send a WebSocket create") }) { server, provider ->
            provider.httpHooksActive = { true }
            val chunks = provider.completeStream("system", listOf(user("hello"))).toList()

            assertEquals("done", chunks.filterIsInstance<AIStreamChunk.Final>().single().response.content)
            assertEquals(0, server.handshakeCount)
            assertTrue(server.creates.isEmpty())
            assertEquals(1, server.httpCount)
            val request = server.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/v1/responses", request.path)
            assertEquals("Bearer local-test-key", request.headers["authorization"])
            val body = JsonParser.parseString(request.body).asJsonObject
            assertTrue(body["stream"].asBoolean)
            assertFalse(body["store"].asBoolean)
            assertFalse(body.has("type"))
        }
    }

    private fun user(text: String) = AgentMessage.UserMessage(id = "user-$text", content = text)

    private fun completed(id: String, output: String = TEXT_OUTPUT): String =
        """{"type":"response.completed","response":{"id":"$id","status":"completed","output":$output,"usage":{"input_tokens":7,"output_tokens":2,"input_tokens_details":{"cached_tokens":3}}}}"""

    private suspend fun expectUnknown(block: suspend () -> Unit): ResponsesWebSocketOutcomeUnknownException = try {
        block()
        throw AssertionError("Expected ResponsesWebSocketOutcomeUnknownException")
    } catch (error: ResponsesWebSocketOutcomeUnknownException) {
        error
    }

    private fun assertSingleUnconfirmedCreate(server: ResponsesWebSocketTestServer, chunks: List<AIStreamChunk>) {
        assertEquals(1, server.handshakeCount)
        assertEquals(1, server.creates.size)
        assertEquals(0, server.httpCount)
        assertTrue(chunks.none { it is AIStreamChunk.Final || it is AIStreamChunk.Retrying })
    }

    private suspend fun withAdapter(
        onCreate: (ResponsesWebSocketTestServer.Connection, com.google.gson.JsonObject) -> Unit,
        block: suspend (ResponsesWebSocketTestServer, OpenAIAdapter) -> Unit
    ) {
        ResponsesWebSocketTestServer("data: ${completed("resp_sse")}\n\n", onCreate).use { server ->
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
            val api = Retrofit.Builder().baseUrl(server.url).client(client)
                .addConverterFactory(GsonConverterFactory.create()).build().create(OpenAIApi::class.java)
            val provider = OpenAIAdapter(api, client).apply {
                apiKey = "local-test-key"
                baseUrl = server.url
                model = "gpt-4-turbo"
                logSessionId = "integration-session"
                useResponseApi = true
                useResponseWebSocket = true
                firstByteTimeoutMs = 3_000
                streamIdleTimeoutMs = 2_000
                maxNetworkRetries = 0
            }
            try {
                withTimeout(6_000) { block(server, provider) }
            } finally {
                try {
                    provider.close()
                } finally {
                    client.dispatcher.cancelAll()
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdownNow()
                    assertTrue("OkHttp dispatcher did not stop", client.dispatcher.executorService.awaitTermination(2, TimeUnit.SECONDS))
                }
            }
        }
    }

    private companion object {
        const val TEXT_OUTPUT = """[{"type":"message","id":"msg_local","role":"assistant","status":"completed","content":[{"type":"output_text","text":"done","annotations":[]}]}]"""
        const val TOOL_OUTPUT = """[{"type":"function_call","id":"fc_local","call_id":"call_local","name":"readFile","arguments":"{\"path\":\"a.txt\"}","status":"completed"}]"""
    }
}
