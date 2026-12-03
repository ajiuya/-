package com.aicode.feature.agent.domain.provider

import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.plugin.runtime.PluginHookDispatcher
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.IOException
import javax.inject.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProviderKeyEntryRoutingTest {
    private enum class Route(val type: ProviderType, val model: String, val auth: String, val responses: Boolean = false) {
        CHAT(ProviderType.OPENAI, "gpt-5.6-sol", "authorization"),
        RESPONSES(ProviderType.OPENAI, "gpt-5.6-sol", "authorization", true),
        MESSAGES(ProviderType.ANTHROPIC, "claude-sonnet-4-6", "x-api-key"),
        GENERATE(ProviderType.GEMINI, "gemini-3-flash-preview", "x-goog-api-key"),
        INTERACTIONS(ProviderType.GEMINI, "gemini-3-flash-preview", "x-goog-api-key", true)
    }

    private class SwitchTrace(provider: AIProvider) {
        val failedIds = mutableListOf<String>()
        val triedSnapshots = mutableListOf<Set<String>>()
        val triedReferences = mutableListOf<Set<String>>()
        val errors = mutableListOf<String>()
        val outcomes = mutableListOf<KeySwitchOutcome>()

        init {
            val original = requireNotNull(provider.keySwitcher)
            provider.keySwitcher = { error, failedId, tried ->
                failedIds += failedId
                triedSnapshots += tried.toSet()
                triedReferences += tried
                errors += error.toString()
                original(error, failedId, tried).also { if (it != null) outcomes += it }
            }
        }
    }

    private val metadata = mockk<ModelMetadataService>()
    private val settings = mockk<GeneralSettingsRepository>()
    private val providerIds = mutableSetOf<String>()
    private val messages = listOf(AgentMessage.UserMessage(content = "entry route check"))

    @Before
    fun setUp() {
        mockkObject(AILogger, FileLogger)
        every { AILogger.logRequest(any(), any(), any(), any(), any(), any()) } returns 0
        every { AILogger.logResponse(any(), any(), any(), any()) } returns Unit
        every { AILogger.logError(any(), any(), any(), any()) } returns Unit
        every { AILogger.beginRawSse(any(), any(), any()) } returns mockk(relaxed = true)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        coEvery { metadata.resolve(any(), any(), any()) } coAnswers {
            ModelMetadata(thirdArg(), contextTokens = 64_000, outputTokens = 8192)
        }
        coEvery { settings.firstByteTimeoutMs() } returns 3_000
        coEvery { settings.streamIdleTimeoutMs() } returns 0
        coEvery { settings.maxNetworkRetries() } returns 0
        coEvery { settings.speedTier() } returns SpeedTier.STANDARD
    }

    @After
    fun tearDown() {
        providerIds.forEach { ReasoningLearning.clear(it) }
        unmockkObject(AILogger, FileLogger)
    }

    private fun factory(
        wire: KeyRoutingWireFixture? = null,
        rotator: ProviderKeyRotator = ProviderKeyRotator(),
        client: OkHttpClient = mockk(relaxed = true)
    ) = ProviderInstanceFactory(
        openAIApi = wire?.api(OpenAIApi::class.java) ?: mockk(),
        anthropicApi = wire?.api(AnthropicApi::class.java) ?: mockk(),
        geminiApi = wire?.api(GeminiApi::class.java) ?: mockk(),
        modelMetadataService = metadata, generalSettingsRepository = settings, keyRotator = rotator,
        requestConcurrencyLimiter = ProviderRequestConcurrencyLimiter(), webSocketClient = client,
        httpHooks = Provider { mockk<PluginHookDispatcher>(relaxed = true) }
    )

    private fun config(route: Route, entries: List<ProviderKey>, mainUrl: String) = AIProviderConfig(
        id = "entry-${route.name}".also { providerIds += it }, name = "Entry routing", type = route.type,
        apiKey = "unused", multiKeyEnabled = true, apiKeys = entries, keyCooldownMinutes = 60,
        baseUrl = mainUrl, defaultModel = route.model, useResponseApi = route.responses,
        customHeaders = mapOf("X-Entry-Key" to "{{API_KEY}}", "X-Entry-Session" to "{{SESSION_ID}}",
            "X-Entry-Pair" to "{{SESSION_ID}}/{{API_KEY}}")
    )

    @Test(timeout = 20_000)
    fun chatCompleteRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.CHAT, false)

    @Test(timeout = 20_000)
    fun chatSseRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.CHAT, true)

    @Test(timeout = 20_000)
    fun responsesCompleteRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.RESPONSES, false)

    @Test(timeout = 20_000)
    fun responsesSseRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.RESPONSES, true)

    @Test(timeout = 20_000)
    fun anthropicCompleteRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.MESSAGES, false)

    @Test(timeout = 20_000)
    fun anthropicSseRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.MESSAGES, true)

    @Test(timeout = 20_000)
    fun geminiGenerateCompleteRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.GENERATE, false)

    @Test(timeout = 20_000)
    fun geminiGenerateSseRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.GENERATE, true)

    @Test(timeout = 20_000)
    fun geminiInteractionsCompleteRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.INTERACTIONS, false)

    @Test(timeout = 20_000)
    fun geminiInteractionsSseRetriesTheOtherEntryWithTheSameCredential() = retryRoute(Route.INTERACTIONS, true)

    @Test(timeout = 20_000)
    fun emptyOverrideOnSuccessorRestoresTheProviderAddress() = retryRoute(Route.CHAT, false, true)

    private fun retryRoute(route: Route, stream: Boolean, emptyOverride: Boolean = false) = runBlocking(Dispatchers.IO) {
        KeyRoutingWireFixture(rejected()).use { firstWire ->
            KeyRoutingWireFixture(success(route, stream)).use { secondWire ->
                val first = ProviderKey(TOKEN, baseUrl = firstWire.baseUrl + "first/")
                val secondUrl = secondWire.baseUrl + "second/"
                val second = ProviderKey(TOKEN, baseUrl = if (emptyOverride) " \t " else secondUrl)
                val config = config(route, listOf(first, second), secondUrl)
                val rotator = ProviderKeyRotator()
                val factory = factory(firstWire, rotator)
                val provider = factory.create(config, SESSION)
                try {
                    assertEquals(first, provider.keyEntry)
                    val trace = SwitchTrace(provider)
                    val chunks = invoke(provider, stream)
                    assertEquals(listOf(first.id), trace.failedIds)
                    assertEquals(listOf(setOf(first.id)), trace.triedSnapshots)
                    assertEquals(setOf(first.id, second.id), trace.triedReferences.single())
                    assertEquals(second, trace.outcomes.single().newEntry)
                    assertEquals(TOKEN, trace.outcomes.single().newKey)
                    assertEquals(secondUrl, trace.outcomes.single().newBaseUrl)
                    assertEquals(second, provider.keyEntry)
                    assertEquals(second.id, provider.currentKeyId())
                    assertEquals(secondUrl, provider.baseUrl)
                    assertEquals(TOKEN, provider.apiKey)
                    assertRequest(firstWire.requests().single(), route, "first/" + path(route, stream))
                    assertRequest(secondWire.requests().single(), route, "second/" + path(route, stream))
                    assertEquals(2, firstWire.requests().size + secondWire.requests().size)
                    assertEquals(second, rotator.currentEntry(config))
                    if (stream) assertEquals(listOf(AIStreamChunk.KeySwitched(2, 2)), chunks.filterIsInstance<AIStreamChunk.KeySwitched>())
                    assertNoToken(chunks.joinToString() + trace.errors.joinToString())
                    val sticky = factory.create(config, SESSION)
                    try {
                        assertEquals(second, sticky.keyEntry)
                        assertEquals(secondUrl, sticky.baseUrl)
                    } finally {
                        sticky.close()
                    }
                } finally {
                    provider.close()
                }
            }
        }
    }

    @Test(timeout = 20_000)
    fun exhaustedSameValueEntriesStopAfterTwoRequestsAndKeepTheLastRelayAvailable() = runBlocking(Dispatchers.IO) {
        KeyRoutingWireFixture(rejected()).use { firstWire ->
            KeyRoutingWireFixture(rejected()).use { secondWire ->
                val first = ProviderKey(TOKEN, baseUrl = firstWire.baseUrl)
                val second = ProviderKey(TOKEN, baseUrl = secondWire.baseUrl)
                val config = config(Route.CHAT, listOf(first, second), secondWire.baseUrl)
                val rotator = ProviderKeyRotator()
                val provider = factory(firstWire, rotator).create(config, SESSION)
                try {
                    val trace = SwitchTrace(provider)
                    val error = runCatching { invoke(provider, true) }.exceptionOrNull()
                    assertTrue(error is AllKeysFailedException)
                    assertEquals(listOf(first.id, second.id), trace.failedIds)
                    assertEquals(listOf(setOf(first.id), setOf(first.id, second.id)), trace.triedSnapshots)
                    assertEquals(1, trace.outcomes.size)
                    assertEquals(1, firstWire.requests().size)
                    assertEquals(1, secondWire.requests().size)
                    assertEquals(second, provider.keyEntry)
                    assertEquals(second, rotator.activeEntry(config, "next-session"))
                    assertNoToken(generateSequence(error) { it.cause }.take(8).joinToString { it.message.orEmpty() })
                } finally {
                    provider.close()
                }
            }
        }
    }

    @Test(timeout = 20_000)
    fun unrelatedClientFailureDoesNotChangeTheEntryOrContactTheOtherRelay() = runBlocking(Dispatchers.IO) {
        KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"unsupported shape\"}}", 422)).use { firstWire ->
            KeyRoutingWireFixture(success(Route.CHAT, false)).use { secondWire ->
                val first = ProviderKey(TOKEN, baseUrl = firstWire.baseUrl)
                val second = ProviderKey(TOKEN, baseUrl = secondWire.baseUrl)
                val provider = factory(firstWire).create(config(Route.CHAT, listOf(first, second), secondWire.baseUrl), SESSION)
                try {
                    val trace = SwitchTrace(provider)
                    val error = runCatching { invoke(provider, false) }.exceptionOrNull()
                    assertTrue(error is EnrichedHttpException)
                    assertEquals(422, (error as EnrichedHttpException).statusCode)
                    assertTrue(trace.outcomes.isEmpty())
                    assertEquals(first, provider.keyEntry)
                    assertEquals(first.baseUrl, provider.baseUrl)
                    assertEquals(1, firstWire.requests().size)
                    assertTrue(secondWire.requests().isEmpty())
                    assertNoToken(error.toString())
                } finally {
                    provider.close()
                }
            }
        }
    }

    @Test(timeout = 20_000)
    fun responsesWebSocketHandshakeFailureSwitchesEntryUrlWithoutChangingTheCredential() = runBlocking {
        val client = mockk<OkHttpClient>()
        val socket = mockk<WebSocket>(relaxed = true)
        val handshakes = mutableListOf<Request>()
        val payloads = mutableListOf<String>()
        lateinit var listener: WebSocketListener
        every { client.newWebSocket(any(), any()) } answers {
            val request = firstArg<Request>()
            listener = secondArg()
            handshakes += request
            val code = if (handshakes.size == 1) 401 else 101
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("synthetic handshake").body("".toResponseBody()).build()
            if (code == 401) listener.onFailure(socket, IOException("handshake rejected"), response)
            else listener.onOpen(socket, response)
            socket
        }
        every { socket.send(any<String>()) } answers {
            payloads += firstArg<String>()
            listener.onMessage(socket, """{"type":"response.completed","response":{"id":"entry-response","status":"completed","output":[]}}""")
            true
        }
        val first = ProviderKey(TOKEN, baseUrl = "http://127.0.0.1:18081/first/")
        val second = ProviderKey(TOKEN, baseUrl = "http://127.0.0.1:18082/second/")
        val config = config(Route.RESPONSES, listOf(first, second), second.baseUrl).copy(useResponseWebSocket = true)
        val provider = factory(client = client).create(config, SESSION)
        try {
            val trace = SwitchTrace(provider)
            val chunks = provider.completeStream("system", messages).toList()
            assertEquals(listOf(first.baseUrl + "v1/responses", second.baseUrl + "v1/responses"), handshakes.map { it.url.toString() })
            assertEquals(2, handshakes.size)
            assertEquals(1, payloads.size)
            handshakes.forEach {
                assertTrue("handshake authentication uses only the credential", it.header("Authorization") == "Bearer $TOKEN")
                assertTrue("handshake placeholder uses only the credential", it.header("X-Entry-Key") == TOKEN)
                assertEquals(SESSION, it.header("X-Entry-Session"))
                assertTrue(it.header("X-Entry-Pair") == "$SESSION/$TOKEN")
            }
            assertEquals(listOf(first.id), trace.failedIds)
            assertEquals(listOf(setOf(first.id)), trace.triedSnapshots)
            assertEquals(setOf(first.id, second.id), trace.triedReferences.single())
            assertEquals(second, provider.keyEntry)
            assertEquals(listOf(AIStreamChunk.KeySwitched(2, 2)), chunks.filterIsInstance<AIStreamChunk.KeySwitched>())
            assertEquals(1, chunks.filterIsInstance<AIStreamChunk.Final>().size)
            assertNoToken(chunks.joinToString() + trace.errors.joinToString())
        } finally {
            provider.close()
        }
    }

    @Test
    fun manualCredentialEditsUseValueFallbackAndLegacyOutcomesClearEntryState() = runBlocking {
        val first = ProviderKey(TOKEN, baseUrl = "https://first.example.test/")
        val providers = listOf<AIProvider>(OpenAIAdapter(mockk(), mockk(relaxed = true)), AnthropicAdapter(mockk()), GeminiAdapter(mockk()))
        for (provider in providers) {
            try {
                provider.apiKey = first.value
                provider.keyEntry = first
                provider.baseUrl = first.baseUrl
                val tried = mutableSetOf(first.id)
                provider.keySwitcher = { _, failedId, seen ->
                    assertEquals(first.id, failedId)
                    assertEquals(setOf(first.id), seen)
                    KeySwitchOutcome("synthetic-legacy-next", 2, 2)
                }
                provider.switchKeyOnFailure(IllegalStateException("synthetic failure"), tried)
                assertNull(provider.keyEntry)
                assertEquals("synthetic-legacy-next", provider.apiKey)
                assertEquals(first.baseUrl, provider.baseUrl)
                assertEquals(setOf(first.id, "synthetic-legacy-next"), tried)
                provider.keyEntry = first
                provider.apiKey = "synthetic-manually-edited"
                assertEquals("synthetic-manually-edited", provider.currentKeyId())
            } finally {
                provider.close()
            }
        }
    }

    private suspend fun invoke(provider: AIProvider, stream: Boolean): List<AIStreamChunk> = if (stream) {
        provider.completeStream("system", messages).toList().also {
            assertEquals("ok", it.filterIsInstance<AIStreamChunk.Final>().single().response.content)
        }
    } else {
        assertEquals("ok", provider.complete("system", messages).content)
        emptyList()
    }

    private fun assertRequest(request: KeyRoutingWireFixture.RecordedRequest, route: Route, expectedPath: String) {
        assertEquals("POST", request.method)
        assertEquals("/$expectedPath", request.path)
        val expectedAuth = if (route.type == ProviderType.OPENAI) "Bearer $TOKEN" else TOKEN
        assertTrue("authentication uses only the credential", request.headers[route.auth] == expectedAuth)
        assertTrue("key placeholder uses only the credential", request.headers["x-entry-key"] == TOKEN)
        assertEquals(SESSION, request.headers["x-entry-session"])
        assertTrue("combined placeholders use only the credential", request.headers["x-entry-pair"] == "$SESSION/$TOKEN")
        assertFalse(request.headers.values.any { it.contains('\u0000') })
    }

    private fun assertNoToken(text: String) {
        assertFalse("events and errors must not expose the credential", text.contains(TOKEN))
        assertFalse("events and errors must not expose the identity delimiter", text.contains('\u0000'))
    }

    private fun path(route: Route, stream: Boolean): String = when (route) {
        Route.CHAT -> "v1/chat/completions"
        Route.RESPONSES -> "v1/responses"
        Route.MESSAGES -> "v1/messages"
        Route.GENERATE -> "v1beta/models/${route.model}" + if (stream) ":streamGenerateContent?alt=sse" else ":generateContent"
        Route.INTERACTIONS -> "v1beta/interactions" + if (stream) "?alt=sse" else ""
    }

    private fun rejected() = KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"synthetic rejection\"}}", 401)

    private fun success(route: Route, stream: Boolean): KeyRoutingWireFixture.Reply {
        val json = when (route) {
            Route.CHAT -> """{"id":"chat","object":"chat.completion","created":0,"model":"${route.model}","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
            Route.RESPONSES -> """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}"""
            Route.MESSAGES -> """{"id":"msg","type":"message","role":"assistant","model":"${route.model}","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}"""
            Route.GENERATE -> """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"ok"}]}}]}"""
            Route.INTERACTIONS -> """{"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"ok"}]}]}"""
        }
        val body = if (!stream) json else when (route) {
            Route.CHAT -> "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"
            Route.RESPONSES -> "data: {\"type\":\"response.completed\",\"response\":$json}\n\n"
            Route.MESSAGES -> "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"
            Route.GENERATE -> "data: $json\n\n"
            Route.INTERACTIONS -> "data: {\"event_type\":\"interaction.completed\",\"interaction\":$json}\n\n"
        }
        return KeyRoutingWireFixture.Reply(body, streaming = stream)
    }

    private companion object {
        const val TOKEN = "synthetic-shared-entry-token"
        const val SESSION = "entry-routing-session"
    }
}
