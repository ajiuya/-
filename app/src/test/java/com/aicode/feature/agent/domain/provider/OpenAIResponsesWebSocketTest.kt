package com.aicode.feature.agent.domain.provider

import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.data.remote.openai.ResponsesEvent
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.agent.domain.tool.ToolCall
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback

class OpenAIResponsesWebSocketTest {
    private class Fixture {
        val api = mockk<OpenAIApi>()
        val client = mockk<OkHttpClient>()
        val socket = mockk<WebSocket>(relaxed = true)
        val handshakes = mutableListOf<Request>()
        val payloads = mutableListOf<JsonObject>()
        lateinit var listener: WebSocketListener
        var reply: (Fixture) -> Unit = { it.text(completed("r${it.payloads.size}")) }
        var handshake: (Fixture, Request) -> Unit = { fixture, request ->
            fixture.listener.onOpen(fixture.socket, response(request, 101))
        }
        val adapter: OpenAIAdapter

        init {
            every { client.newWebSocket(any(), any()) } answers {
                val request = firstArg<Request>()
                handshakes.add(request)
                listener = secondArg()
                handshake(this@Fixture, request)
                socket
            }
            every { socket.send(any<String>()) } answers {
                payloads.add(JsonParser.parseString(firstArg<String>()).asJsonObject)
                reply(this@Fixture)
                true
            }
            adapter = OpenAIAdapter(api, client).apply {
                apiKey = "test-key"
                useResponseApi = true
                useResponseWebSocket = true
                model = "gpt-6-astra"
                logSessionId = "session"
                firstByteTimeoutMs = 1_000
                maxNetworkRetries = 0
            }
        }

        fun text(text: String) = listener.onMessage(socket, text)

        suspend fun send(messages: List<AgentMessage> = listOf(AgentMessage.UserMessage(content = "hello"))): List<AIStreamChunk> =
            adapter.completeStream("system", messages).toList()
    }

    @Test
    fun firstCreatePreservesStoreFalsePriorityAndMergedHeaders() = runTest {
        val fixture = Fixture()
        fixture.adapter.speedTierSource = { SpeedTier.FAST }
        fixture.adapter.customHeaders = mapOf("OpenAI-Beta" to "other=1, responses_websockets=old", "X-Session" to "{{SESSION_ID}}")
        fixture.send()
        val frame = fixture.payloads.single()
        assertEquals("response.create", frame.get("type").asString)
        assertFalse(frame.get("store").asBoolean)
        assertEquals("priority", frame.get("service_tier").asString)
        assertFalse(frame.has("stream"))
        assertFalse(frame.has("background"))
        assertFalse(frame.has("previous_response_id"))
        assertEquals("other=1, responses_websockets=2026-02-06", fixture.handshakes.single().header("OpenAI-Beta"))
        assertEquals("session", fixture.handshakes.single().header("X-Session"))
        fixture.adapter.close()
    }

    @Test
    fun confirmedToolCallSurvivesCanonicalPrefixAndSendsOnlyToolOutput() = runTest {
        val fixture = Fixture()
        fixture.reply = { it.text(completed("r${it.payloads.size}", """[{"type":"function_call","call_id":"c1","name":"readFile","arguments":"{\"path\":\"a.kt\"}"}]""")) }
        val user = AgentMessage.UserMessage(content = "read file")
        val first = fixture.send(listOf(user)).filterIsInstance<AIStreamChunk.Final>().single().response
        val call = first.toolCalls.single()
        assertEquals("c1", call.id)
        fixture.send(listOf(
            user,
            AgentMessage.AssistantMessage(content = first.content, toolCalls = first.toolCalls),
            AgentMessage.ToolResultMessage(id = call.id, toolName = call.name, result = "file")
        ))
        val continuation = fixture.payloads.last()
        assertEquals(1, fixture.handshakes.size)
        assertEquals("r1", continuation.get("previous_response_id").asString)
        assertEquals(1, continuation.getAsJsonArray("input").size())
        assertEquals("function_call_output", continuation.getAsJsonArray("input")[0].asJsonObject.get("type").asString)
        fixture.adapter.close()
    }

    @Test
    fun editedAndCompactedInputStartFullChainsOnSameSocket() = runTest {
        val fixture = Fixture()
        fixture.send()
        fixture.send(listOf(AgentMessage.UserMessage(content = "edited")))
        fixture.send(emptyList())
        assertEquals(1, fixture.handshakes.size)
        fixture.payloads.forEach { assertFalse(it.has("previous_response_id")) }
        assertEquals(1, fixture.payloads.last().getAsJsonArray("input").size())
        fixture.adapter.close()
    }

    @Test
    fun identityChangesCancelSocketAndClearContinuation() = runTest {
        val fixture = Fixture()
        fixture.send()
        val changes: List<() -> Unit> = listOf(
            { fixture.adapter.apiKey = "second-key" },
            { fixture.adapter.baseUrl = "https://other.example/" },
            { fixture.adapter.model = "gpt-5.2" },
            { fixture.adapter.logSessionId = "second-session" },
            { fixture.adapter.customHeaders = mapOf("X-Test" to "changed") }
        )
        changes.forEach { change ->
            change()
            fixture.send()
            assertFalse(fixture.payloads.last().has("previous_response_id"))
        }
        assertEquals(6, fixture.handshakes.size)
        verify(atLeast = 5) { fixture.socket.cancel() }
        fixture.adapter.close()
    }

    @Test
    fun embeddedProxySwitchStopAndRestartRebuildSocketAfterHealthyRequestFinishes() = runTest {
        val previousProxy = AppProxy.embedded
        val fixture = Fixture()
        val user = AgentMessage.UserMessage(content = "hello")
        val continuation = listOf(user, AgentMessage.AssistantMessage(content = "done"), AgentMessage.UserMessage(content = "next"))
        try {
            AppProxy.embedded = mockk<LoopbackProxy>()
            val activeRequestSent = CompletableDeferred<Unit>()
            fixture.reply = { activeRequestSent.complete(Unit) }
            val activeRequest = async { fixture.send(listOf(user)) }
            activeRequestSent.await()

            AppProxy.embedded = mockk<LoopbackProxy>()
            fixture.text(completed("r1", """[{"type":"message","content":[{"type":"output_text","text":"done"}]}]"""))
            assertEquals("done", activeRequest.await().filterIsInstance<AIStreamChunk.Final>().single().response.content)
            assertEquals(1, fixture.handshakes.size)
            verify(exactly = 0) { fixture.socket.cancel() }

            fixture.reply = { it.text(completed("r${it.payloads.size}")) }
            fixture.send(continuation)
            assertEquals(2, fixture.handshakes.size)
            assertFalse(fixture.payloads.last().has("previous_response_id"))
            val fullInput = fixture.payloads.last().getAsJsonArray("input")
            assertEquals(4, fullInput.size())

            AppProxy.embedded = null
            fixture.send(continuation)
            assertEquals(3, fixture.handshakes.size)
            assertFalse(fixture.payloads.last().has("previous_response_id"))
            assertEquals(fullInput, fixture.payloads.last().getAsJsonArray("input"))

            AppProxy.embedded = mockk<LoopbackProxy>()
            fixture.send(continuation)
            assertEquals(4, fixture.handshakes.size)
            assertFalse(fixture.payloads.last().has("previous_response_id"))
            assertEquals(fullInput, fixture.payloads.last().getAsJsonArray("input"))

            fixture.send(continuation + AgentMessage.UserMessage(content = "again"))
            assertEquals(4, fixture.handshakes.size)
            assertEquals(5, fixture.payloads.size)
            assertEquals("r4", fixture.payloads.last().get("previous_response_id").asString)
            assertEquals(1, fixture.payloads.last().getAsJsonArray("input").size())
            verify(exactly = 3) { fixture.socket.cancel() }
        } finally {
            AppProxy.embedded = previousProxy
            fixture.adapter.close()
        }
    }

    @Test
    fun finalConsumerCancellationKeepsCommittedSocketReusable() = runTest {
        val fixture = Fixture()
        val user = AgentMessage.UserMessage(content = "hello")
        fixture.adapter.completeStream("system", listOf(user)).takeWhile { it !is AIStreamChunk.Final }.toList()
        fixture.send(listOf(user, AgentMessage.UserMessage(content = "next")))
        assertEquals(1, fixture.handshakes.size)
        assertEquals("r1", fixture.payloads.last().get("previous_response_id").asString)
        fixture.adapter.close()
    }

    @Test
    fun hooksActivatedAfterHandshakeRouteToOriginalSseBeforeSend() = runTest {
        val fixture = Fixture()
        var hooks = false
        fixture.adapter.httpHooksActive = { hooks }
        fixture.handshake = { f, request ->
            hooks = true
            f.listener.onOpen(f.socket, response(request, 101))
        }
        every { fixture.api.streamResponses(any(), any(), any(), any()) } returns sseCall()
        fixture.send()
        assertTrue(fixture.payloads.isEmpty())
        verify(exactly = 1) { fixture.api.streamResponses(any(), any(), any(), any()) }
        verify { fixture.socket.cancel() }
        fixture.adapter.close()
    }

    @Test
    fun handshake401CanSwitchKeyBeforeAnyCreateWasSent() = runTest {
        val fixture = Fixture()
        fixture.handshake = { f, request ->
            if (f.handshakes.size == 1) f.listener.onFailure(f.socket, IOException("handshake"), response(request, 401))
            else f.listener.onOpen(f.socket, response(request, 101))
        }
        fixture.adapter.keySwitcher = { _, _, _ -> KeySwitchOutcome("second-key", 2, 2) }
        fixture.send()
        assertEquals(2, fixture.handshakes.size)
        assertEquals(1, fixture.payloads.size)
        assertEquals("Bearer second-key", fixture.handshakes.last().header("Authorization"))
        fixture.adapter.close()
    }

    @Test
    fun sentRequestRejectsUnknownAndPreviousNotFoundCodesWithoutReplay() = runTest {
        for (code in listOf("unrecognized_code", "previous_response_not_found", "rate_limit_exceeded")) {
            val fixture = Fixture()
            fixture.adapter.maxNetworkRetries = 3
            var keySwitches = 0
            fixture.adapter.keySwitcher = { _, _, _ -> keySwitches++; KeySwitchOutcome("second", 2, 2) }
            fixture.reply = { it.text("""{"type":"error","code":"$code","message":"rejected"}""") }
            assertUnknown { fixture.send() }
            assertEquals(1, fixture.payloads.size)
            assertEquals(1, fixture.handshakes.size)
            assertEquals(0, keySwitches)
            fixture.adapter.close()
        }
    }

    @Test
    fun malformedBinaryOverflowAndMissingTerminalAlwaysFailAndDiscard() = runTest {
        val failures: List<(Fixture) -> Unit> = listOf(
            { it.text("{invalid") },
            { it.listener.onMessage(it.socket, "binary".encodeUtf8()) },
            { f -> repeat(33) { f.text("""{"type":"response.in_progress"}""") } },
            { it.listener.onClosing(it.socket, 1000, "closed") },
            { it.text("""{"type":"response.completed","response":{"id":"r1","status":"completed"}}""") },
            { it.text("""{"type":"response.created","response":{"id":"r1"}}"""); it.text(completed("wrong")) },
            { it.text(completed("r1")); it.listener.onClosing(it.socket, 1000, "closed"); it.adapter.apiKey = "changed" }
        )
        failures.forEach { failure ->
            val fixture = Fixture()
            fixture.reply = failure
            assertUnknown { fixture.send() }
            assertEquals(1, fixture.payloads.size)
            verify { fixture.socket.cancel() }
            fixture.adapter.close()
        }
    }

    @Test
    fun confirmedTerminalQueuedBeforePeerCloseStillSucceedsWithoutCachingDeadSocket() = runTest {
        val closes: List<(Fixture) -> Unit> = listOf(
            { it.listener.onClosing(it.socket, 1000, "closed") },
            { it.listener.onFailure(it.socket, IOException("closed after terminal"), null) }
        )
        closes.forEach { close ->
            val fixture = Fixture()
            fixture.reply = { it.text(completed("r1")); close(it) }
            assertEquals(1, fixture.send().filterIsInstance<AIStreamChunk.Final>().size)
            fixture.reply = { it.text(completed("r2")) }
            fixture.send()
            assertEquals(2, fixture.handshakes.size)
            assertFalse(fixture.payloads.last().has("previous_response_id"))
            fixture.adapter.close()
        }
    }

    @Test
    fun firstContentAndIdleTimeoutAfterSendDoNotReplay() = runTest {
        for ((first, idle) in listOf(40L to 0L, 0L to 40L)) {
            val fixture = Fixture()
            fixture.adapter.firstByteTimeoutMs = first
            fixture.adapter.streamIdleTimeoutMs = idle
            fixture.reply = {}
            val error = assertUnknown { fixture.send() }
            if (first > 0) {
                assertTrue(error.cause is FirstContentTimeoutException)
                assertEquals(first, (error.cause as FirstContentTimeoutException).timeoutMs)
            } else {
                assertTrue(error.cause is StreamIdleTimeoutException)
                assertEquals(idle, (error.cause as StreamIdleTimeoutException).timeoutMs)
            }
            assertEquals(1, fixture.payloads.size)
            verify { fixture.socket.cancel() }
            fixture.adapter.close()
        }
    }

    @Test
    fun cancellationDiscardsSocketAndSameProviderSerializesRequests() = runTest {
        val fixture = Fixture()
        val sent = CompletableDeferred<Unit>()
        fixture.reply = { sent.complete(Unit) }
        val first = launch { fixture.adapter.completeStream("system", emptyList()).collect() }
        sent.await()
        first.cancelAndJoin()
        verify { fixture.socket.cancel() }
        fixture.reply = { it.text(completed("r${it.payloads.size}")) }
        fixture.send()
        assertEquals(2, fixture.handshakes.size)
        assertFalse(fixture.payloads.last().has("previous_response_id"))
        val two = async { fixture.send() }
        val three = async { fixture.send() }
        two.await()
        three.await()
        assertEquals(2, fixture.handshakes.size)
        assertEquals(4, fixture.payloads.size)
        fixture.adapter.close()
    }

    @Test
    fun confirmedAssistantEncoderKeepsPendingCallsAndEncryptedReasoning() {
        val response = AIResponse(
            content = "",
            toolCalls = listOf(ToolCall("c1", "readFile", mapOf("path" to JsonPrimitive("a.kt")))),
            thinkingBlocksJson = """{"type":"reasoning","encrypted_content":"encrypted","summary":[]}"""
        )
        val confirmed = buildResponsesConfirmedAssistant(response)
        assertEquals(listOf("reasoning", "function_call"), confirmed.map { it["type"] })
        assertEquals("c1", confirmed.last()["call_id"])
        val history = buildResponsesInput("", "system", listOf(AgentMessage.AssistantMessage(content = "", toolCalls = response.toolCalls)))
        assertTrue(history.isEmpty())
    }

    @Test
    fun strictTerminalReplacesLargeTextAndReasoningDeltaWithoutDoubleCharging() {
        val content = "x".repeat(MAX_STREAM_CHARS / 2 + 1024)
        for (isReasoning in listOf(false, true)) {
            val acc = ResponsesStreamAccumulator(strictWebSocket = true)
            acc.accept(JsonObject().apply {
                addProperty("type", if (isReasoning) ResponsesEvent.REASONING_TEXT_DELTA else ResponsesEvent.OUTPUT_TEXT_DELTA)
                addProperty("delta", content)
            })
            val item = JsonObject().apply {
                addProperty("type", if (isReasoning) "reasoning" else "message")
                add("content", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("type", if (isReasoning) "reasoning_text" else "output_text")
                        addProperty("text", content)
                    })
                })
            }
            acc.accept(terminal(JsonArray().apply { add(item) }))
            assertTrue(acc.terminated)
            assertEquals(content, if (isReasoning) acc.toResponse().reasoning else acc.toResponse().content)
        }
    }

    @Test
    fun strictTerminalStillRejectsOversizedTextReasoningAndCombinedToolsOrImages() {
        for (kind in listOf("text", "reasoning", "tool", "image")) {
            val output = JsonArray()
            val content = "x".repeat(if (kind == "text" || kind == "reasoning") MAX_STREAM_CHARS + 1 else MAX_STREAM_CHARS / 2)
            output.add(JsonObject().apply {
                addProperty("type", if (kind == "reasoning") "reasoning" else "message")
                add("content", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("type", if (kind == "reasoning") "reasoning_text" else "output_text")
                        addProperty("text", content)
                    })
                })
            })
            if (kind == "tool" || kind == "image") {
                val additional = "y".repeat(MAX_STREAM_CHARS / 2 + 1)
                output.add(JsonObject().apply {
                    if (kind == "tool") {
                        addProperty("type", "function_call")
                        addProperty("call_id", "c1")
                        addProperty("name", "readFile")
                        addProperty("arguments", JsonObject().apply { addProperty("path", additional) }.toString())
                    } else {
                        addProperty("type", "image_generation_call")
                        addProperty("result", additional)
                    }
                })
            }
            val acc = ResponsesStreamAccumulator(strictWebSocket = true)
            acc.accept(JsonObject().apply {
                addProperty("type", ResponsesEvent.OUTPUT_TEXT_DELTA)
                addProperty("delta", "seed")
            })
            val error = try { acc.accept(terminal(output)); null } catch (error: StreamApiException) { error }
            assertEquals("response_too_large for $kind", "response_too_large", error?.code)
        }
    }

    private fun terminal(output: JsonArray): JsonObject = JsonObject().apply {
        addProperty("type", ResponsesEvent.COMPLETED)
        add("response", JsonObject().apply {
            addProperty("id", "budget-response")
            addProperty("status", "completed")
            add("output", output)
        })
    }

    private suspend fun assertUnknown(block: suspend () -> Unit): ResponsesWebSocketOutcomeUnknownException {
        val error = try { block(); null } catch (error: Throwable) { error }
        assertTrue("Expected unknown outcome, got ${error?.javaClass?.simpleName}", error is ResponsesWebSocketOutcomeUnknownException)
        return error as ResponsesWebSocketOutcomeUnknownException
    }

    companion object {
        private fun completed(id: String, output: String = "[]") =
            """{"type":"response.completed","response":{"id":"$id","status":"completed","output":$output}}"""

        private fun response(request: Request, code: Int): Response = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("test").body("".toResponseBody()).build()

        private fun sseCall(): Call<ResponseBody> {
            val call = mockk<Call<ResponseBody>>()
            every { call.enqueue(any()) } answers {
                firstArg<Callback<ResponseBody>>().onResponse(call, retrofit2.Response.success(("data: " + completed("sse") + "\n\n").toResponseBody()))
            }
            every { call.cancel() } returns Unit
            every { call.isCanceled } returns false
            return call
        }
    }
}
