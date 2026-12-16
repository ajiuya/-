package com.aicode.feature.agent.domain.provider

import com.aicode.core.net.NetworkStatus
import com.aicode.core.network.HttpRequestBodyTransformed
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageResponse
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.ToolCall
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.HttpException
import retrofit2.Response

class AnthropicStreamErrorTest {
    private var wasOnline = true

    @Before
    fun setUp() {
        wasOnline = NetworkStatus.isOnline
        NetworkStatus.update(true)
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
        NetworkStatus.update(wasOnline)
    }

    @Test
    fun serverError_retriesAreBoundedAndPreserveSseCodeAtEof() = runTest {
        assertBoundedRetry("server_error", RetryErrorKind.SERVER_ERROR)
    }

    @Test
    fun serverIsOverloaded_retriesAreBoundedAndPreserveSseCodeAtEof() = runTest {
        assertBoundedRetry("server_is_overloaded", RetryErrorKind.SERVER_OVERLOADED)
    }

    @Test
    fun overloadedError_retriesAreBoundedAndPreserveSseCodeAtEof() = runTest {
        assertBoundedRetry("overloaded_error", RetryErrorKind.UNKNOWN)
    }

    @Test
    fun invalidRequest_followedByMessageStop_doesNotRetryOrEmitFinal() = runTest {
        val api = FakeApi { sseBody(errorLine("invalid_request_error"), messageStop) }
        val adapter = adapter(api, maxRetries = 2)
        val keyFailures = mutableListOf<Throwable>()
        adapter.keySwitcher = { error, _, _ ->
            keyFailures += error
            null
        }
        val chunks = mutableListOf<AIStreamChunk>()

        val error = expectStreamError(adapter, chunks)

        assertEquals("invalid_request_error", error.code)
        assertEquals("upstream failure", error.message)
        assertSame(error, keyFailures.single())
        assertEquals(1, api.calls.size)
        assertTrue(chunks.none { it is AIStreamChunk.Retrying || it is AIStreamChunk.Final })
    }

    @Test
    fun partialTextThenServerErrorDoesNotReplayOrRetry() = runTest {
        val delivered = CountDownLatch(1)
        val api = FakeApi { partialThenServerError(delivered) }
        val chunks = mutableListOf<AIStreamChunk>()

        val error = expectStreamError(adapter(api, maxRetries = 2), chunks, textDelivered = delivered)

        assertEquals("server_error", error.code)
        assertEquals("upstream failure", error.message)
        assertEquals(1, api.calls.size)
        assertEquals(listOf("test-key-1"), api.requestedKeys)
        assertEquals(listOf(AIStreamChunk.TextDelta("partial")), chunks)
    }

    @Test
    fun rateLimitBeforeContent_switchesKeyAndReissuesWithoutNetworkRetry() = runTest {
        val api = FakeApi { attempt ->
            when (attempt) {
                0 -> sseBody(errorLine("rate_limit_error"), messageStop)
                1 -> sseBody(textLine("recovered"), messageStop)
                else -> throw AssertionError("Unexpected extra request")
            }
        }
        val adapter = adapter(api, maxRetries = 0)
        val keyFailures = mutableListOf<Throwable>()
        val triedKeys = mutableListOf<Set<String>>()
        adapter.keySwitcher = { error, currentKey, tried ->
            assertEquals("test-key-1", currentKey)
            keyFailures += error
            triedKeys += tried.toSet()
            KeySwitchOutcome("test-key-2", 2, 2)
        }

        val chunks = adapter.completeStream("", emptyList()).buffer(0).toList()

        assertEquals("rate_limit_error", (keyFailures.single() as StreamApiException).code)
        assertEquals(listOf(setOf("test-key-1")), triedKeys)
        assertEquals(listOf("test-key-1", "test-key-2"), api.requestedKeys)
        assertEquals("test-key-2", adapter.apiKey)
        assertEquals(listOf(AIStreamChunk.KeySwitched(2, 2)), chunks.filterIsInstance<AIStreamChunk.KeySwitched>())
        assertTrue(chunks.none { it is AIStreamChunk.Retrying })
        assertEquals("recovered", chunks.filterIsInstance<AIStreamChunk.Final>().single().response.content)
    }

    @Test
    fun partialTextThenRateLimit_switchesKeyForLaterWithoutReplayOrFinal() = runTest {
        val api = FakeApi {
            sseBody(textLine("partial"), errorLine("rate_limit_error"), messageStop)
        }
        val adapter = adapter(api, maxRetries = 2)
        val keyFailures = mutableListOf<Throwable>()
        adapter.keySwitcher = { error, currentKey, tried ->
            assertEquals("test-key-1", currentKey)
            assertEquals(setOf("test-key-1"), tried)
            keyFailures += error
            KeySwitchOutcome("test-key-2", 2, 2)
        }
        val chunks = mutableListOf<AIStreamChunk>()

        val error = expectStreamError(adapter, chunks)

        assertEquals("rate_limit_error", error.code)
        assertSame(error, keyFailures.single())
        assertEquals(listOf("test-key-1"), api.requestedKeys)
        assertEquals("test-key-2", adapter.apiKey)
        assertTrue(chunks.none {
            it is AIStreamChunk.Retrying || it is AIStreamChunk.KeySwitched || it is AIStreamChunk.Final
        })
    }

    @Test
    fun malformedJsonAndWrongFieldTypes_skipOnlyBadLines() = runTest {
        val api = FakeApi {
            sseBody(
                textLine("before"),
                "data: {",
                "data: []",
                """data: {"type":{}}""",
                """data: {"type":"content_block_delta","delta":[]}""",
                """data: {"type":"message_start","message":{"usage":{"input_tokens":{}}}}""",
                textLine("after"),
                messageStop
            )
        }

        val chunks = adapter(api).completeStream("", emptyList()).buffer(0).toList()

        assertEquals(listOf("before", "after"), chunks.filterIsInstance<AIStreamChunk.TextDelta>().map { it.text })
        assertEquals("beforeafter", chunks.filterIsInstance<AIStreamChunk.Final>().single().response.content)
        assertEquals(1, api.calls.size)
        assertTrue(chunks.none { it is AIStreamChunk.Retrying })
    }

    @Test
    fun responseBodyCancellation_propagatesWithoutRetryOrFinalAndClosesBody() = runTest {
        val cancellation = CancellationException("cancelled while reading SSE")
        var closed = false
        val bodySource = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long = throw cancellation

            override fun close() {
                closed = true
                super.close()
            }
        }.buffer()
        val api = FakeApi {
            object : ResponseBody() {
                override fun contentType(): MediaType = "text/event-stream".toMediaType()
                override fun contentLength(): Long = -1L
                override fun source(): BufferedSource = bodySource
            }
        }
        val chunks = mutableListOf<AIStreamChunk>()
        val adapter = adapter(api, maxRetries = 2)
        var keySwitches = 0
        adapter.keySwitcher = { _, _, _ -> keySwitches++; null }

        try {
            adapter.completeStream("", emptyList()).filterNot { it is AIStreamChunk.RequestQueued || it == AIStreamChunk.RequestStarted }.buffer(0).toList(chunks)
            throw AssertionError("Expected CancellationException")
        } catch (e: CancellationException) {
            assertEquals(cancellation.message, e.message)
        }

        assertEquals(1, api.calls.size)
        assertTrue(chunks.isEmpty())
        assertTrue(closed)
        assertEquals(0, keySwitches)
    }

    @Test
    fun messageStop_emitsNormalFinalWithUsageAndIgnoresTrailingError() = runTest {
        val api = FakeApi {
            sseBody(
                """data: {"type":"message_start","message":{"usage":{"input_tokens":1,"cache_read_input_tokens":2,"cache_creation_input_tokens":3}}}""",
                textLine("ok"),
                """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":7,"cache_creation_input_tokens":3}}""",
                messageStop,
                errorLine("server_error")
            )
        }

        val chunks = adapter(api).completeStream("", emptyList()).buffer(0).toList()

        val response = chunks.filterIsInstance<AIStreamChunk.Final>().single().response
        assertEquals("ok", response.content)
        assertEquals("end_turn", response.stopReason)
        assertEquals(20, response.inputTokens)
        assertEquals(5, response.outputTokens)
        assertEquals(7, response.cachedInputTokens)
        assertEquals(3, response.cacheCreationTokens)
        assertTrue(response.toolCalls.isEmpty())
        assertTrue(chunks.none { it is AIStreamChunk.Retrying || it is AIStreamChunk.KeySwitched })
        assertEquals(1, api.calls.size)
    }

    @Test
    fun httpSignatureErrorBeforeContent_mapsFinalRequestAndNeverSwitchesKey() = runTest {
        val raw = signatureBody("messages.3.content.1: Invalid `signature` in `thinking` block")
        val api = FakeApi { throw AssertionError("Expected HTTP failure") }.apply {
            httpResponse = { Response.error(400, raw.toResponseBody("application/json".toMediaType())) }
        }
        val adapter = adapter(api, maxRetries = 2)
        var keySwitches = 0
        adapter.keySwitcher = { _, _, _ -> keySwitches++; KeySwitchOutcome("replacement", 2, 2) }
        val chunks = mutableListOf<AIStreamChunk>()

        val error = try {
            adapter.completeStream("", signatureHistory()).filterNot { it is AIStreamChunk.RequestQueued || it == AIStreamChunk.RequestStarted }.buffer(0).toList(chunks)
            throw AssertionError("Expected signature recovery")
        } catch (e: ThinkingSignatureInvalidException) {
            e
        }

        assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
        assertEquals("assistant-b", error.fromMessageId)
        assertEquals(raw, error.upstreamErrorBody)
        assertTrue(error.cause is HttpException)
        assertEquals(400, (error.cause as HttpException).code())
        assertEquals(0, keySwitches)
        assertEquals(listOf("test-key-1"), api.requestedKeys)
        assertEquals(1, api.calls.size)
        assertTrue(chunks.isEmpty())
        assertEquals(listOf("user", "assistant", "user", "assistant"), api.requests.single().messages.map { it.role })
    }

    @Test
    fun maskedHttpSignatureErrorBeforeContent_hasOnlySentSignedSources() = runTest {
        val raw = signatureBody("messages.***.content.***: Invalid signature in thinking block")
        val api = FakeApi { throw AssertionError("Expected HTTP failure") }.apply {
            httpResponse = { Response.error(400, raw.toResponseBody("application/json".toMediaType())) }
        }

        val error = try {
            adapter(api).completeStream("", signatureHistory()).buffer(0).toList()
            throw AssertionError("Expected signature recovery")
        } catch (e: ThinkingSignatureInvalidException) {
            e
        }

        assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
        assertNull(error.fromMessageId)
        assertEquals(1, api.calls.size)
    }

    @Test
    fun transformedHttpSignatureErrors_preserveBodyWithoutRecoveryKeySwitchOrRetry() = runTest {
        for (prefix in listOf("messages.3.content.1: ", "", "messages.***.content.***: ")) {
            val raw = signatureBody(prefix + "Invalid signature in thinking block")
            val response = transformedHttpResponse(raw)
            val api = FakeApi { throw AssertionError("Expected HTTP failure") }.apply {
                httpResponse = { response }
            }
            val adapter = adapter(api, maxRetries = 2)
            var keySwitches = 0
            adapter.keySwitcher = { _, _, _ -> keySwitches++; null }
            val chunks = mutableListOf<AIStreamChunk>()

            val error = try {
                adapter.completeStream("", signatureHistory()).filterNot { it is AIStreamChunk.RequestQueued || it == AIStreamChunk.RequestStarted }.buffer(0).toList(chunks)
                throw AssertionError("Expected HTTP error for transformed request")
            } catch (e: EnrichedHttpException) {
                e
            }

            assertEquals(400, error.statusCode)
            assertEquals(raw, error.upstreamErrorBody)
            val httpError = error.cause as HttpException
            assertSame(response, httpError.response())
            assertSame(HttpRequestBodyTransformed, httpError.response()!!.raw().request.tag(HttpRequestBodyTransformed::class.java))
            assertEquals(1, api.calls.size)
            assertEquals(0, keySwitches)
            assertEquals(listOf("test-key-1"), api.requestedKeys)
            assertEquals("test-key-1", adapter.apiKey)
            assertTrue(chunks.isEmpty())
        }
    }

    @Test
    fun invalidHttpSignaturePosition_preservesBodyWithoutRecoveryOrKeySwitch() = runTest {
        val raw = signatureBody("messages.2.content.0: Invalid signature in thinking block")
        val api = FakeApi { throw AssertionError("Expected HTTP failure") }.apply {
            httpResponse = { Response.error(400, raw.toResponseBody("application/json".toMediaType())) }
        }
        val adapter = adapter(api)
        var keySwitches = 0
        adapter.keySwitcher = { _, _, _ -> keySwitches++; null }

        val error = try {
            adapter.completeStream("", signatureHistory()).buffer(0).toList()
            throw AssertionError("Expected HTTP failure")
        } catch (e: EnrichedHttpException) {
            e
        }

        assertEquals(raw, error.upstreamErrorBody)
        assertEquals(0, keySwitches)
        assertEquals(1, api.calls.size)
    }

    @Test
    fun partialContentThenHttpSignatureError_neverCreatesRecoveryOrSwitchesKey() = runTest {
        val prefixes = listOf(
            textLine("partial"),
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"partial thought"}}""",
            """data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tool-1","name":"readFile","input":{}}}"""
        )
        for (prefix in prefixes) {
            val raw = signatureBody("messages.1.content.0: Invalid signature in thinking block")
            val httpError = HttpException(Response.error<ResponseBody>(400, raw.toResponseBody("application/json".toMediaType())))
            val contentConsumed = CountDownLatch(1)
            val api = FakeApi { failingBody(prefix, httpError) {
                check(contentConsumed.await(5, TimeUnit.SECONDS)) { "Partial content was not consumed before the HTTP failure" }
            } }
            val adapter = adapter(api, maxRetries = 2)
            var keySwitches = 0
            adapter.keySwitcher = { _, _, _ -> keySwitches++; KeySwitchOutcome("replacement", 2, 2) }
            val chunks = mutableListOf<AIStreamChunk>()

            val error = try {
                adapter.completeStream("", signatureHistory()).buffer(0).collect { chunk ->
                    chunks += chunk
                    if (chunk is AIStreamChunk.TextDelta || chunk is AIStreamChunk.ReasoningDelta || chunk is AIStreamChunk.ToolCallDeclared) {
                        contentConsumed.countDown()
                    }
                }
                throw AssertionError("Expected HTTP error after content")
            } catch (e: EnrichedHttpException) {
                e
            } finally {
                contentConsumed.countDown()
            }

            assertSame(httpError, error.cause)
            assertEquals(raw, error.upstreamErrorBody)
            assertEquals(0, keySwitches)
            assertEquals(1, api.calls.size)
            assertTrue(chunks.any { it is AIStreamChunk.TextDelta || it is AIStreamChunk.ReasoningDelta || it is AIStreamChunk.ToolCallDeclared })
            assertTrue(chunks.none { it is AIStreamChunk.Retrying || it is AIStreamChunk.KeySwitched || it is AIStreamChunk.Final })
        }
    }

    @Test
    fun contentDeliveredAfterNetworkRetryStopsFurtherAttempts() = runTest {
        val delivered = CountDownLatch(1)
        val api = FakeApi { attempt ->
            when (attempt) {
                0 -> sseBody(errorLine("server_error"))
                1 -> partialThenServerError(delivered)
                else -> throw AssertionError("Content-bearing stream must not be replayed")
            }
        }
        val adapter = adapter(api, maxRetries = 2)
        var keySwitches = 0
        adapter.keySwitcher = { _, _, _ -> keySwitches++; null }
        val chunks = mutableListOf<AIStreamChunk>()

        val error = expectStreamError(adapter, chunks, signatureHistory(), delivered)

        assertEquals("server_error", error.code)
        assertEquals("upstream failure", error.message)
        assertEquals(0, keySwitches)
        assertEquals(2, api.calls.size)
        assertEquals(listOf("test-key-1", "test-key-1"), api.requestedKeys)
        assertEquals(
            listOf(AIStreamChunk.Retrying(1, 2, RetryErrorInfo(RetryErrorKind.SERVER_ERROR)), AIStreamChunk.TextDelta("partial")),
            chunks
        )
    }

    @Test
    fun signatureTextInSseError_isNotAnHttp400Recovery() = runTest {
        val detail = "Invalid signature in thinking block"
        val api = FakeApi { sseBody("""data: {"type":"error","error":{"type":"invalid_request_error","message":"$detail"}}""") }
        val chunks = mutableListOf<AIStreamChunk>()

        val error = expectStreamError(adapter(api), chunks)

        assertEquals(detail, error.message)
        assertEquals(1, api.calls.size)
        assertTrue(chunks.isEmpty())
    }

    private fun signatureHistory(): List<AgentMessage> {
        val calls = listOf("c1", "c2").map { ToolCall(it, "readFile", JsonObject(emptyMap())) }
        return listOf(
            AgentMessage.UserMessage(content = "hi"),
            AgentMessage.ToolResultMessage(id = "orphan", toolName = "readFile", result = "ignored"),
            AgentMessage.AssistantMessage(id = "empty", content = ""),
            AgentMessage.AssistantMessage(id = "assistant-a", content = "", signature = "sig-a", reasoning = "a", toolCalls = calls),
            AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "a"),
            AgentMessage.ToolResultMessage(id = "c2", toolName = "readFile", result = "b"),
            AgentMessage.AssistantMessage(id = "empty-2", content = ""),
            AgentMessage.AssistantMessage(
                id = "assistant-b",
                content = "answer",
                thinkingBlocksJson = """[{"type":"redacted_thinking","data":"opaque"},{"type":"thinking","thinking":"b","signature":"sig-b"}]"""
            )
        )
    }

    private fun signatureBody(message: String) = Gson().toJson(mapOf("error" to mapOf("message" to message)))

    private fun transformedHttpResponse(raw: String): Response<ResponseBody> {
        val request = Request.Builder()
            .url("https://example.com/v1/messages")
            .tag(HttpRequestBodyTransformed::class.java, HttpRequestBodyTransformed)
            .build()
        val rawResponse = okhttp3.Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .build()
        return Response.error(raw.toResponseBody("application/json".toMediaType()), rawResponse)
    }

    private fun partialThenServerError(delivered: CountDownLatch) = splitBody(textLine("partial")) {
        check(delivered.await(5, TimeUnit.SECONDS)) { "Text was not delivered before the SSE error" }
        errorLine("server_error") + "\n\n" + messageStop
    }

    private fun failingBody(prefix: String, failure: Exception, beforeFailure: (() -> Unit)? = null): ResponseBody =
        splitBody(prefix) {
            beforeFailure?.invoke()
            throw failure
        }

    private fun splitBody(prefix: String, afterPrefix: () -> String): ResponseBody {
        val source = object : ForwardingSource(Buffer().writeUtf8(prefix + "\n\n")) {
            private val tail by lazy { Buffer().writeUtf8(afterPrefix() + "\n\n") }

            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                return if (read == -1L) tail.read(sink, byteCount) else read
            }
        }.buffer()
        return object : ResponseBody() {
            override fun contentType(): MediaType = "text/event-stream".toMediaType()
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = source
        }
    }

    private suspend fun assertBoundedRetry(code: String, kind: RetryErrorKind) {
        val api = FakeApi { sseBody(errorLine(code)) }
        val adapter = adapter(api, maxRetries = 2)
        val keyFailures = mutableListOf<Throwable>()
        adapter.keySwitcher = { error, _, _ ->
            keyFailures += error
            null
        }
        val chunks = mutableListOf<AIStreamChunk>()

        val error = expectStreamError(adapter, chunks)

        assertEquals(code, error.code)
        assertEquals("upstream failure", error.message)
        assertEquals(3, api.calls.size)
        assertEquals(
            listOf(
                AIStreamChunk.Retrying(1, 2, RetryErrorInfo(kind)),
                AIStreamChunk.Retrying(2, 2, RetryErrorInfo(kind))
            ),
            chunks.filterIsInstance<AIStreamChunk.Retrying>()
        )
        assertTrue(keyFailures.isEmpty())
        assertTrue(chunks.none { it is AIStreamChunk.Final })
    }

    private suspend fun expectStreamError(
        adapter: AnthropicAdapter,
        chunks: MutableList<AIStreamChunk>,
        history: List<AgentMessage> = emptyList(),
        textDelivered: CountDownLatch? = null
    ): StreamApiException = try {
        adapter.completeStream("", history)
            .filterNot { it is AIStreamChunk.RequestQueued || it == AIStreamChunk.RequestStarted }.buffer(0).collect { chunk ->
                chunks += chunk
                if (chunk is AIStreamChunk.TextDelta) textDelivered?.countDown()
            }
        throw AssertionError("Expected StreamApiException")
    } catch (e: StreamApiException) {
        e
    }

    private fun adapter(api: AnthropicApi, maxRetries: Int = 0) = AnthropicAdapter(api).apply {
        apiKey = "test-key-1"
        firstByteTimeoutMs = 0L
        streamIdleTimeoutMs = 0L
        maxNetworkRetries = maxRetries
    }

    private fun errorLine(code: String) =
        """data: {"type":"error","error":{"type":"$code","message":"upstream failure"}}"""

    private fun textLine(text: String) =
        """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}"""

    private fun sseBody(vararg lines: String): ResponseBody =
        (lines.joinToString("\n\n") + "\n\n").toResponseBody("text/event-stream".toMediaType())

    private val messageStop = """data: {"type":"message_stop"}"""

    private class FakeApi(private val newBody: (Int) -> ResponseBody) : AnthropicApi {
        val calls = mutableListOf<FakeCall>()
        val requestedKeys = mutableListOf<String>()
        val requests = mutableListOf<AnthropicMessageRequest>()
        var httpResponse: ((Int) -> Response<ResponseBody>)? = null

        override suspend fun createMessage(
            url: String,
            apiKey: String,
            version: String,
            extraHeaders: Map<String, String>,
            request: AnthropicMessageRequest
        ): AnthropicMessageResponse = throw UnsupportedOperationException("Streaming test only")

        override fun streamMessage(
            url: String,
            apiKey: String,
            version: String,
            extraHeaders: Map<String, String>,
            request: AnthropicMessageRequest
        ): Call<ResponseBody> {
            val attempt = calls.size
            requestedKeys += apiKey
            requests += request
            return FakeCall(url) { httpResponse?.invoke(attempt) ?: Response.success(newBody(attempt)) }.also { calls += it }
        }
    }

    private class FakeCall(
        private val url: String,
        private val newResponse: () -> Response<ResponseBody>
    ) : Call<ResponseBody> {
        @Volatile private var executed = false
        @Volatile private var cancelled = false

        override fun execute(): Response<ResponseBody> {
            check(!executed)
            executed = true
            return newResponse()
        }

        override fun enqueue(callback: Callback<ResponseBody>) {
            callback.onResponse(this, execute())
        }

        override fun isExecuted(): Boolean = executed
        override fun cancel() { cancelled = true }
        override fun isCanceled(): Boolean = cancelled
        override fun clone(): Call<ResponseBody> = FakeCall(url, newResponse)
        override fun request(): Request = Request.Builder().url(url).build()
        override fun timeout(): Timeout = Timeout.NONE
    }
}
