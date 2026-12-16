package com.aicode.feature.agent.domain.provider

import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.google.gson.JsonObject
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KeyBaseUrlRoutingTest {
    private enum class Protocol(val model: String, val authHeader: String) {
        CHAT("gpt-5.6-sol", "authorization"),
        RESPONSES("gpt-5.6-sol", "authorization"),
        MESSAGES("claude-sonnet-4-6", "x-api-key"),
        GENERATE("gemini-3-flash-preview", "x-goog-api-key"),
        INTERACTIONS("gemini-3-flash-preview", "x-goog-api-key")
    }

    private val providerIds = mutableSetOf<String>()
    private val user = listOf(AgentMessage.UserMessage(content = "route-check"))

    @Before
    fun setUp() {
        mockkObject(AILogger, FileLogger)
        every { AILogger.logRequest(any(), any(), any(), any(), any(), any()) } returns 0
        every { AILogger.logResponse(any(), any(), any(), any()) } returns Unit
        every { AILogger.logError(any(), any(), any(), any()) } returns Unit
        every { AILogger.beginRawSse(any(), any(), any()) } returns mockk(relaxed = true)
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        providerIds.forEach { ReasoningLearning.clear(it) }
        unmockkObject(AILogger, FileLogger)
    }

    @Test(timeout = 20_000)
    fun chat_complete_routes_independent_independent_default() = routeChain(Protocol.CHAT, false, false)

    @Test(timeout = 20_000)
    fun chat_stream_routes_independent_independent_default() = routeChain(Protocol.CHAT, true, false)

    @Test(timeout = 20_000)
    fun responses_complete_routes_independent_independent_default() = routeChain(Protocol.RESPONSES, false, false)

    @Test(timeout = 20_000)
    fun responses_stream_routes_independent_independent_default() = routeChain(Protocol.RESPONSES, true, false)

    @Test(timeout = 20_000)
    fun messages_complete_routes_independent_independent_default() = routeChain(Protocol.MESSAGES, false, false)

    @Test(timeout = 20_000)
    fun messages_stream_routes_independent_independent_default() = routeChain(Protocol.MESSAGES, true, false)

    @Test(timeout = 20_000)
    fun generate_complete_routes_independent_independent_default() = routeChain(Protocol.GENERATE, false, false)

    @Test(timeout = 20_000)
    fun generate_stream_routes_independent_independent_default() = routeChain(Protocol.GENERATE, true, false)

    @Test(timeout = 20_000)
    fun interactions_complete_routes_independent_independent_default() = routeChain(Protocol.INTERACTIONS, false, false)

    @Test(timeout = 20_000)
    fun interactions_stream_routes_independent_independent_default() = routeChain(Protocol.INTERACTIONS, true, false)

    @Test(timeout = 20_000)
    fun chat_complete_preserves_full_urls_across_switches() = routeChain(Protocol.CHAT, false, true)

    @Test(timeout = 20_000)
    fun chat_stream_preserves_full_urls_across_switches() = routeChain(Protocol.CHAT, true, true)

    @Test(timeout = 20_000)
    fun responses_complete_preserves_full_urls_across_switches() = routeChain(Protocol.RESPONSES, false, true)

    @Test(timeout = 20_000)
    fun responses_stream_preserves_full_urls_across_switches() = routeChain(Protocol.RESPONSES, true, true)

    @Test(timeout = 20_000)
    fun messages_complete_preserves_full_urls_across_switches() = routeChain(Protocol.MESSAGES, false, true)

    @Test(timeout = 20_000)
    fun messages_stream_preserves_full_urls_across_switches() = routeChain(Protocol.MESSAGES, true, true)

    @Test(timeout = 20_000)
    fun generate_complete_preserves_full_urls_across_switches() = routeChain(Protocol.GENERATE, false, true)

    @Test(timeout = 20_000)
    fun generate_stream_preserves_full_urls_across_switches() = routeChain(Protocol.GENERATE, true, true)

    @Test(timeout = 20_000)
    fun interactions_complete_preserves_full_urls_across_switches() = routeChain(Protocol.INTERACTIONS, false, true)

    @Test(timeout = 20_000)
    fun interactions_stream_preserves_full_urls_across_switches() = routeChain(Protocol.INTERACTIONS, true, true)

    @Test(timeout = 20_000)
    fun generate_complete_handles_model_name_base_on_each_attempt() = routeChain(Protocol.GENERATE, false, false, true)

    @Test(timeout = 20_000)
    fun generate_stream_handles_model_name_base_on_each_attempt() = routeChain(Protocol.GENERATE, true, false, true)

    @Test(timeout = 20_000)
    fun chat_unknown_failures_do_not_switch() = unknownFailure(Protocol.CHAT)

    @Test(timeout = 20_000)
    fun responses_unknown_failures_do_not_switch() = unknownFailure(Protocol.RESPONSES)

    @Test(timeout = 20_000)
    fun messages_unknown_failures_do_not_switch() = unknownFailure(Protocol.MESSAGES)

    @Test(timeout = 20_000)
    fun generate_unknown_failures_do_not_switch() = unknownFailure(Protocol.GENERATE)

    @Test(timeout = 20_000)
    fun interactions_unknown_failures_do_not_switch() = unknownFailure(Protocol.INTERACTIONS)

    @Test(timeout = 20_000)
    fun chat_exhaustion_preserves_all_keys_failure() = exhaustedKeys(Protocol.CHAT)

    @Test(timeout = 20_000)
    fun responses_exhaustion_preserves_all_keys_failure() = exhaustedKeys(Protocol.RESPONSES)

    @Test(timeout = 20_000)
    fun messages_exhaustion_preserves_all_keys_failure() = exhaustedKeys(Protocol.MESSAGES)

    @Test(timeout = 20_000)
    fun generate_exhaustion_preserves_all_keys_failure() = exhaustedKeys(Protocol.GENERATE)

    @Test(timeout = 20_000)
    fun interactions_exhaustion_preserves_all_keys_failure() = exhaustedKeys(Protocol.INTERACTIONS)

    @Test(timeout = 20_000)
    fun chat_failed_attempt_learning_stays_at_its_endpoint() = failedAttemptLearning(Protocol.CHAT)

    @Test(timeout = 20_000)
    fun responses_failed_attempt_learning_stays_at_its_endpoint() = failedAttemptLearning(Protocol.RESPONSES)

    @Test(timeout = 20_000)
    fun messages_failed_attempt_learning_stays_at_its_endpoint() = failedAttemptLearning(Protocol.MESSAGES)

    @Test(timeout = 20_000)
    fun generate_failed_attempt_learning_stays_at_its_endpoint() = failedAttemptLearning(Protocol.GENERATE)

    @Test(timeout = 20_000)
    fun interactions_failed_attempt_learning_stays_at_its_endpoint() = failedAttemptLearning(Protocol.INTERACTIONS)

    @Test(timeout = 20_000)
    fun chat_stream_content_failure_updates_future_target_without_replay() = afterContentFailure(Protocol.CHAT)

    @Test(timeout = 20_000)
    fun responses_stream_content_failure_updates_future_target_without_replay() = afterContentFailure(Protocol.RESPONSES)

    @Test(timeout = 20_000)
    fun messages_stream_content_failure_updates_future_target_without_replay() = afterContentFailure(Protocol.MESSAGES)

    @Test(timeout = 20_000)
    fun interactions_stream_content_failure_updates_future_target_without_replay() = afterContentFailure(Protocol.INTERACTIONS)

    @Test(timeout = 30_000)
    fun provider_instances_and_sessions_keep_independent_targets_and_headers() = runBlocking(Dispatchers.IO) {
        for (protocol in Protocol.entries) for (stream in listOf(false, true)) {
            KeyRoutingWireFixture(unauthorized(), success(protocol, stream)).use { a ->
                KeyRoutingWireFixture(success(protocol, stream)).use { b ->
                    val id = providerId()
                    val first = adapter(protocol, a, id, "session-one")
                    val second = adapter(protocol, a, id, "session-two")
                    val aUrl = a.baseUrl + "shared/"
                    val bUrl = b.baseUrl + "independent/"
                    first.baseUrl = aUrl
                    second.baseUrl = aUrl
                    first.keySwitcher = { _, _, _ -> KeySwitchOutcome("synthetic-b", 2, 2, bUrl) }
                    invoke(first, stream)
                    invoke(second, stream)
                    assertEquals(bUrl, first.baseUrl)
                    assertEquals(aUrl, second.baseUrl)
                    assertTrue("second provider retains its credential", second.apiKey == "synthetic-a")
                    assertAttempt(a.requests()[0], protocol, stream, "shared/" + apiPath(protocol, stream), "synthetic-a", "session-one")
                    assertAttempt(a.requests()[1], protocol, stream, "shared/" + apiPath(protocol, stream), "synthetic-a", "session-two")
                    assertAttempt(b.requests().single(), protocol, stream, "independent/" + apiPath(protocol, stream), "synthetic-b", "session-one")
                }
            }
        }
    }

    private fun routeChain(protocol: Protocol, stream: Boolean, full: Boolean, modelBase: Boolean = false) = runBlocking(Dispatchers.IO) {
        KeyRoutingWireFixture(unauthorized()).use { a ->
            KeyRoutingWireFixture(unauthorized()).use { b ->
                KeyRoutingWireFixture(success(protocol, stream)).use { c ->
                    val endpoints = if (full) {
                        listOf(a.baseUrl + "a/exact?route=a", b.baseUrl + "b/exact?route=b", c.baseUrl + "default/exact?route=c")
                    } else if (modelBase) {
                        listOf(a.baseUrl + "a/v1beta/models/${protocol.model}/", b.baseUrl + "b/api/v2/", c.baseUrl + "default/models/${protocol.model}")
                    } else {
                        listOf(a.baseUrl + "a/", b.baseUrl + "b/api/v2/", c.baseUrl + "default/")
                    }
                    val id = providerId()
                    val expectedLevels = listOf("low", "medium", "high")
                    endpoints.forEachIndexed { index, endpoint -> learn(id, protocol.model, endpoint, expectedLevels[index]) }
                    val provider = adapter(protocol, a, id).apply {
                        baseUrl = endpoints[0]
                        useFullUrl = full
                    }
                    var switches = 0
                    provider.keySwitcher = { error, failedKey, tried ->
                        assertTrue(error.isKeySwitchFailure())
                        assertTrue("switch receives the failed attempt credential", failedKey == listOf("synthetic-a", "synthetic-b")[switches])
                        assertEquals(switches + 1, tried.size)
                        switches++
                        KeySwitchOutcome(if (switches == 1) "synthetic-b" else "synthetic-c", switches + 1, 3, endpoints[switches])
                    }
                    val chunks = invoke(provider, stream)
                    assertEquals(2, switches)
                    assertEquals(endpoints[2], provider.baseUrl)
                    if (stream) assertEquals(listOf(2, 3), chunks.filterIsInstance<AIStreamChunk.KeySwitched>().map { it.newIndex })
                    val paths = when {
                        full -> listOf("a/exact?route=a", "b/exact?route=b", "default/exact?route=c")
                        modelBase -> {
                            val action = if (stream) ":streamGenerateContent?alt=sse" else ":generateContent"
                            listOf("a/v1beta/models/${protocol.model}$action", "b/api/v2/" + apiPath(protocol, stream).substringAfter('/'), "default/models/${protocol.model}$action")
                        }
                        else -> listOf("a/" + apiPath(protocol, stream), "b/api/v2/" + apiPath(protocol, stream).substringAfter('/'), "default/" + apiPath(protocol, stream))
                    }
                    listOf(a, b, c).forEachIndexed { index, fixture ->
                        val request = fixture.requests().single()
                        assertAttempt(request, protocol, stream, paths[index], listOf("synthetic-a", "synthetic-b", "synthetic-c")[index], "routing-session")
                        assertEquals(expectedLevels[index], effort(request.body, protocol))
                        assertPayload(request.body, protocol, stream)
                    }
                }
            }
        }
    }

    private fun unknownFailure(protocol: Protocol) = runBlocking(Dispatchers.IO) {
        for (stream in listOf(false, true)) {
            KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"unsupported request shape\"}}", 422)).use { a ->
                KeyRoutingWireFixture(success(protocol, stream)).use { b ->
                    val provider = adapter(protocol, a).apply { baseUrl = a.baseUrl + "original/" }
                    var switches = 0
                    provider.keySwitcher = { error, _, _ ->
                        if (error.isKeySwitchFailure()) {
                            switches++
                            KeySwitchOutcome("synthetic-b", 2, 2, b.baseUrl)
                        } else null
                    }
                    val error = runCatching { invoke(provider, stream) }.exceptionOrNull()
                    assertTrue(error is EnrichedHttpException)
                    assertEquals(422, (error as EnrichedHttpException).statusCode)
                    assertTrue(error.message.orEmpty().contains("unsupported request shape"))
                    assertEquals(0, switches)
                    assertEquals(1, a.requests().size)
                    assertTrue(b.requests().isEmpty())
                    assertEquals(a.baseUrl + "original/", provider.baseUrl)
                }
            }
        }
    }

    private fun exhaustedKeys(protocol: Protocol) = runBlocking(Dispatchers.IO) {
        for (stream in listOf(false, true)) {
            KeyRoutingWireFixture(unauthorized()).use { a ->
                KeyRoutingWireFixture(unauthorized()).use { b ->
                    val provider = adapter(protocol, a).apply { baseUrl = a.baseUrl + "first/" }
                    val exhausted = AllKeysFailedException("All synthetic candidates rejected")
                    var switches = 0
                    provider.keySwitcher = { _, _, tried ->
                        switches++
                        if (switches == 1) KeySwitchOutcome("synthetic-b", 2, 2, b.baseUrl + "second/")
                        else {
                            assertEquals(2, tried.size)
                            throw exhausted
                        }
                    }
                    val failure = runCatching { invoke(provider, stream) }.exceptionOrNull()
                    assertEquals(AllKeysFailedException::class.java, failure?.javaClass)
                    assertEquals(exhausted.message, failure?.message)
                    // 协程堆栈恢复可能复制异常，原异常仍须保留在原因链中。
                    assertTrue(generateSequence(failure) { it.cause }.any { it === exhausted })
                    assertEquals(2, switches)
                    assertEquals(1, a.requests().size)
                    assertEquals(1, b.requests().size)
                }
            }
        }
    }

    @Test(timeout = 20_000)
    fun rejectedMetadataNoneUsesLowestEffortOnNextOpenAIRequestWithoutReplay() = runBlocking(Dispatchers.IO) {
        val rejected = KeyRoutingWireFixture.Reply("""{"error":{"message":"valid levels: low, medium, high"}}""", 400)
        for (protocol in listOf(Protocol.CHAT, Protocol.RESPONSES)) for (stream in listOf(false, true)) {
            KeyRoutingWireFixture(rejected, success(protocol, stream)).use { wire ->
                val provider = adapter(protocol, wire).apply {
                    baseUrl = wire.baseUrl
                    model = "gpt-5.4"
                    reasoningCapability = ModelMetadata(id = model, contextTokens = 1_050_000, supportsReasoning = true,
                        reasoningLevels = listOf("none", "low", "medium", "high", "xhigh")).toReasoningCapability()
                }
                suspend fun send() {
                    if (stream) provider.completeStream("sys", user, reasoningEffort = "none").toList()
                    else provider.complete("sys", user, reasoningEffort = "none")
                }
                assertTrue(runCatching { send() }.isFailure)
                assertEquals("none", effort(wire.requests().single().body, protocol))
                send()
                val next = wire.requests().last().body
                assertFalse(next.has("thinking"))
                assertFalse(next.has("enable_thinking"))
                assertEquals("low", effort(next, protocol))
            }
        }
    }

    private fun failedAttemptLearning(protocol: Protocol) = runBlocking(Dispatchers.IO) {
        for (stream in listOf(false, true)) {
            KeyRoutingWireFixture(unauthorized()).use { a ->
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"valid levels: medium\"}}", 400), success(protocol, stream)).use { b ->
                    val id = providerId()
                    val aUrl = a.baseUrl + "a/"
                    val bUrl = b.baseUrl + "b/"
                    learn(id, protocol.model, aUrl, "low")
                    val provider = adapter(protocol, a, id).apply { baseUrl = aUrl }
                    provider.keySwitcher = { error, _, _ ->
                        if (error.isKeySwitchFailure()) KeySwitchOutcome("synthetic-b", 2, 2, bUrl) else null
                    }
                    assertTrue(runCatching { invoke(provider, stream) }.isFailure)
                    assertEquals(listOf(ReasoningEffort.LOW), ReasoningLearning.recall(id, protocol.model, aUrl)?.levels)
                    assertEquals(listOf(ReasoningEffort.MEDIUM), ReasoningLearning.recall(id, protocol.model, bUrl)?.levels)
                    assertNull(ReasoningLearning.recall(id, protocol.model))
                    invoke(provider, stream)
                    assertEquals("low", effort(a.requests().single().body, protocol))
                    assertEquals(listOf("high", "medium"), b.requests().map { effort(it.body, protocol) })
                }
            }
        }
    }

    private fun afterContentFailure(protocol: Protocol) = runBlocking(Dispatchers.IO) {
        val contentConsumed = CountDownLatch(1)
        val content = contentEvent(protocol)
        KeyRoutingWireFixture(KeyRoutingWireFixture.Reply(
            content + errorEvent(protocol), streaming = true,
            flushPrefix = content, continueAfterPrefix = contentConsumed
        )).use { a ->
            KeyRoutingWireFixture(success(protocol, true)).use { b ->
                val id = providerId()
                val aUrl = a.baseUrl + "a/"
                val bUrl = b.baseUrl + "b/"
                learn(id, protocol.model, bUrl, "medium")
                val provider = adapter(protocol, a, id).apply { baseUrl = aUrl }
                var switches = 0
                provider.keySwitcher = { error, _, _ ->
                    assertTrue(error.isKeySwitchFailure())
                    switches++
                    KeySwitchOutcome("synthetic-b", 2, 2, bUrl)
                }
                val chunks = mutableListOf<AIStreamChunk>()
                val failure = runCatching {
                    provider.completeStream("sys", user, reasoningEffort = "high").collect { chunk ->
                        chunks.add(chunk)
                        if (chunk is AIStreamChunk.TextDelta) contentConsumed.countDown()
                    }
                }.exceptionOrNull()
                assertTrue(failure is StreamApiException)
                assertEquals(1, switches)
                assertEquals("partial", chunks.filterIsInstance<AIStreamChunk.TextDelta>().joinToString("") { it.text })
                assertFalse(chunks.any { it is AIStreamChunk.KeySwitched || it is AIStreamChunk.Retrying || it is AIStreamChunk.Final })
                assertEquals(1, a.requests().size)
                assertTrue(b.requests().isEmpty())
                assertEquals(bUrl, provider.baseUrl)
                assertEquals(listOf(ReasoningEffort.LOW), ReasoningLearning.recall(id, protocol.model, aUrl)?.levels)
                assertEquals(listOf(ReasoningEffort.MEDIUM), ReasoningLearning.recall(id, protocol.model, bUrl)?.levels)
                invoke(provider, true)
                assertEquals("medium", effort(b.requests().single().body, protocol))
                assertAttempt(b.requests().single(), protocol, true, "b/" + apiPath(protocol, true), "synthetic-b", "routing-session")
            }
        }
    }

    private fun adapter(protocol: Protocol, fixture: KeyRoutingWireFixture, id: String = providerId(), session: String = "routing-session"): AIProvider {
        val provider = when (protocol) {
            Protocol.CHAT, Protocol.RESPONSES -> OpenAIAdapter(fixture.api(OpenAIApi::class.java)).apply {
                useResponseApi = protocol == Protocol.RESPONSES
                chatCacheKeyEnabled = true
                requestOutputTokenLimit = 1_234
            }
            Protocol.MESSAGES -> AnthropicAdapter(fixture.api(AnthropicApi::class.java))
            Protocol.GENERATE, Protocol.INTERACTIONS -> GeminiAdapter(fixture.api(GeminiApi::class.java)).apply {
                useResponseApi = protocol == Protocol.INTERACTIONS
            }
        }
        return provider.apply {
            apiKey = "synthetic-a"
            model = protocol.model
            providerId = id
            logSessionId = session
            maxNetworkRetries = 0
            firstByteTimeoutMs = 3_000
            maxOutputTokens = 1_234
            customHeaders = mapOf("X-Route-Key" to "{{API_KEY}}", "X-Route-Session" to "{{SESSION_ID}}", "X-Route-Pair" to "{{SESSION_ID}}/{{API_KEY}}")
        }
    }

    private suspend fun invoke(provider: AIProvider, stream: Boolean): List<AIStreamChunk> {
        val tool = mockk<AgentTool>(relaxed = true)
        every { tool.name } returns "readFile"
        every { tool.description } returns "read a file"
        every { tool.toJsonSchema() } returns mapOf("type" to "object", "properties" to emptyMap<String, Any>())
        return if (stream) {
            provider.completeStream("sys", user, listOf(tool), "high").toList().also {
                assertEquals("ok", it.filterIsInstance<AIStreamChunk.Final>().single().response.content)
            }
        } else {
            assertEquals("ok", provider.complete("sys", user, listOf(tool), "high").content)
            emptyList()
        }
    }

    private fun assertAttempt(request: KeyRoutingWireFixture.RecordedRequest, protocol: Protocol, stream: Boolean, path: String, key: String, session: String) {
        assertEquals("POST", request.method)
        assertEquals("/$path", request.path)
        val expectedAuth = if (protocol.authHeader == "authorization") "Bearer $key" else key
        assertTrue("authentication matches the attempt", request.headers[protocol.authHeader] == expectedAuth)
        assertTrue("key placeholder matches the attempt", request.headers["x-route-key"] == key)
        assertEquals(session, request.headers["x-route-session"])
        assertTrue("combined placeholders match the attempt", request.headers["x-route-pair"] == "$session/$key")
        if (protocol != Protocol.GENERATE) assertEquals(protocol.model, request.body["model"].asString)
        if (protocol != Protocol.GENERATE) assertEquals(stream, request.body["stream"]?.asBoolean ?: false)
    }

    private fun assertPayload(body: JsonObject, protocol: Protocol, stream: Boolean) {
        assertTrue(body.has("tools"))
        when (protocol) {
            Protocol.CHAT -> {
                assertEquals("auto", body["tool_choice"].asString)
                assertEquals(1_234, body["max_completion_tokens"].asInt)
                assertFalse(body.has("max_tokens"))
                assertEquals("routing-session", body["prompt_cache_key"].asString)
                if (stream) assertTrue(body.getAsJsonObject("stream_options")["include_usage"].asBoolean)
            }
            Protocol.RESPONSES -> {
                assertFalse(body["store"].asBoolean)
                assertEquals("auto", body["tool_choice"].asString)
                assertEquals(1_234, body["max_output_tokens"].asInt)
                assertEquals("routing-session", body["prompt_cache_key"].asString)
                assertTrue(body.has("input"))
            }
            Protocol.MESSAGES -> {
                assertEquals(1_234, body["max_tokens"].asInt)
                assertEquals("adaptive", body.getAsJsonObject("thinking")["type"].asString)
                assertEquals("ephemeral", body.getAsJsonArray("system")[0].asJsonObject.getAsJsonObject("cache_control")["type"].asString)
            }
            Protocol.GENERATE -> {
                assertEquals(1_234, body.getAsJsonObject("generationConfig")["maxOutputTokens"].asInt)
                assertTrue(body.has("systemInstruction"))
                assertTrue(body.has("contents"))
            }
            Protocol.INTERACTIONS -> {
                assertFalse(body["store"].asBoolean)
                assertEquals(1_234, body.getAsJsonObject("generation_config")["max_output_tokens"].asInt)
                assertEquals("sys", body["system_instruction"].asString)
                assertTrue(body.has("input"))
            }
        }
    }

    private fun effort(body: JsonObject, protocol: Protocol): String = when (protocol) {
        Protocol.CHAT -> body["reasoning_effort"].asString
        Protocol.RESPONSES -> body.getAsJsonObject("reasoning")["effort"].asString
        Protocol.MESSAGES -> body.getAsJsonObject("output_config")["effort"].asString
        Protocol.GENERATE -> body.getAsJsonObject("generationConfig").getAsJsonObject("thinkingConfig")["thinkingLevel"].asString
        Protocol.INTERACTIONS -> body.getAsJsonObject("generation_config")["thinking_level"].asString
    }

    private fun providerId() = "route-${UUID.randomUUID()}".also { providerIds += it }

    private fun learn(id: String, model: String, endpoint: String, level: String) {
        ReasoningLearning.observe(id, model, IllegalArgumentException("valid levels: $level"), null, endpoint)
    }

    private fun apiPath(protocol: Protocol, stream: Boolean): String = when (protocol) {
        Protocol.CHAT -> "v1/chat/completions"
        Protocol.RESPONSES -> "v1/responses"
        Protocol.MESSAGES -> "v1/messages"
        Protocol.GENERATE -> "v1beta/models/${protocol.model}" + if (stream) ":streamGenerateContent?alt=sse" else ":generateContent"
        Protocol.INTERACTIONS -> "v1beta/interactions" + if (stream) "?alt=sse" else ""
    }

    private fun unauthorized() = KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"synthetic credential rejected\"}}", 401)

    private fun success(protocol: Protocol, stream: Boolean): KeyRoutingWireFixture.Reply {
        val json = when (protocol) {
            Protocol.CHAT -> """{"id":"chat","object":"chat.completion","created":0,"model":"${protocol.model}","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
            Protocol.RESPONSES -> """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}"""
            Protocol.MESSAGES -> """{"id":"msg","type":"message","role":"assistant","model":"${protocol.model}","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}"""
            Protocol.GENERATE -> """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"ok"}]}}]}"""
            Protocol.INTERACTIONS -> """{"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"ok"}]}]}"""
        }
        val body = if (!stream) json else when (protocol) {
            Protocol.CHAT -> "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"
            Protocol.RESPONSES -> "data: {\"type\":\"response.completed\",\"response\":$json}\n\n"
            Protocol.MESSAGES -> "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"
            Protocol.GENERATE -> "data: $json\n\n"
            Protocol.INTERACTIONS -> "data: {\"event_type\":\"interaction.completed\",\"interaction\":$json}\n\n"
        }
        return KeyRoutingWireFixture.Reply(body, streaming = stream)
    }

    private fun contentEvent(protocol: Protocol): String = "data: " + when (protocol) {
        Protocol.CHAT -> """{"choices":[{"delta":{"content":"partial"}}]}"""
        Protocol.RESPONSES -> """{"type":"response.output_text.delta","delta":"partial"}"""
        Protocol.MESSAGES -> """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}"""
        Protocol.INTERACTIONS -> """{"event_type":"step.delta","index":0,"delta":{"type":"text","text":"partial"}}"""
        Protocol.GENERATE -> error("Native stream failure uses the Reader fixture in GeminiAdapterTest")
    } + "\n\n"

    private fun errorEvent(protocol: Protocol): String = "data: " + when (protocol) {
        Protocol.CHAT, Protocol.RESPONSES -> """{"error":{"code":"quota_exceeded","message":"valid levels: low"}}"""
        Protocol.MESSAGES -> """{"type":"error","error":{"type":"quota_exceeded","message":"valid levels: low"}}"""
        Protocol.INTERACTIONS -> """{"event_type":"error","error":{"code":"quota_exceeded","message":"valid levels: low"}}"""
        Protocol.GENERATE -> error("Native stream failure uses the Reader fixture in GeminiAdapterTest")
    } + "\n\n"
}
