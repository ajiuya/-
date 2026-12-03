package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageResponse
import com.aicode.feature.agent.data.remote.anthropic.AnthropicUsage
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aicode.feature.agent.data.remote.openai.ChatCompletionResponse
import com.aicode.feature.agent.data.remote.openai.Choice
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.data.remote.openai.OpenAIChatMessage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderInstanceFactoryRequestTest {
    private val metadata = mockk<ModelMetadataService>()
    private val settings = mockk<GeneralSettingsRepository>()
    private val requests = mutableListOf<CapturedRequest>()

    private data class CapturedRequest(
        val url: String,
        val key: String,
        val headers: Map<String, String>,
        val body: Any
    )

    @After fun tearDown() = ReasoningLearning.clear()

    private fun config(type: ProviderType, model: String) = AIProviderConfig(
        id = "request-provider", name = "Synthetic provider", type = type, apiKey = "unused",
        baseUrl = "https://default.invalid", defaultModel = model, multiKeyEnabled = true,
        apiKeys = listOf(ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")),
        customHeaders = mapOf("X-Key" to "{{API_KEY}}", "X-Session" to "{{SESSION_ID}}")
    )

    private fun factory(
        openAI: OpenAIApi = mockk(),
        anthropic: AnthropicApi = mockk(),
        gemini: GeminiApi = mockk()
    ): ProviderInstanceFactory {
        coEvery { metadata.resolve(any(), any(), any()) } coAnswers {
            ModelMetadata(thirdArg(), contextTokens = 64_000, outputTokens = 8192,
                supportsReasoning = true, reasoningLevels = listOf("low", "high"))
        }
        coEvery { settings.firstByteTimeoutMs() } returns 0
        coEvery { settings.streamIdleTimeoutMs() } returns 0
        coEvery { settings.maxNetworkRetries() } returns 0
        coEvery { settings.speedTier() } returns SpeedTier.STANDARD
        return ProviderInstanceFactory(openAI, anthropic, gemini, metadata, settings, ProviderKeyRotator(), ProviderRequestConcurrencyLimiter(),
            webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
            httpHooks = javax.inject.Provider { mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true) })
    }

    private fun learnEndpointCapabilities(provider: AIProvider) {
        ReasoningLearning.observe(provider.providerId, provider.model, IllegalStateException("valid levels: low"),
            provider.reasoningCapability, "https://first.invalid")
        ReasoningLearning.observe(provider.providerId, provider.model, IllegalStateException("valid levels: high"),
            provider.reasoningCapability, "https://default.invalid")
    }

    private fun capture(url: String, key: String, headers: Map<String, String>, body: Any) {
        requests += CapturedRequest(url, key, headers, body)
        if (requests.size == 1) throw StreamApiException("insufficient_quota", "synthetic quota failure")
    }

    private fun assertRequestPairs(path: String, bearer: Boolean = false) {
        assertEquals(listOf("https://first.invalid/$path", "https://default.invalid/$path"), requests.map { it.url })
        assertEquals(if (bearer) listOf("Bearer one", "Bearer two") else listOf("one", "two"), requests.map { it.key })
        assertEquals(listOf("one", "two"), requests.map { it.headers["X-Key"] })
        assertEquals(listOf("session", "session"), requests.map { it.headers["X-Session"] })
    }

    @Test fun openAIRequestsPairFactorySelectedAddressCredentialsHeadersAndEndpointReasoning() = runBlocking<Unit> {
        val api = mockk<OpenAIApi>()
        val config = config(ProviderType.OPENAI, "gpt-5.6-sol")
        coEvery { api.createChatCompletion(any(), any(), any(), any()) } coAnswers {
            capture(firstArg(), secondArg(), arg(2), arg(3))
            ChatCompletionResponse("id", "chat.completion", 0L, config.effectiveModel,
                listOf(Choice(0, OpenAIChatMessage("assistant", "ok"), null, "stop")), null)
        }
        val provider = factory(openAI = api).create(config, "session")
        learnEndpointCapabilities(provider)

        assertEquals("ok", provider.complete("system", listOf(AgentMessage.UserMessage(content = "hello")),
            reasoningEffort = "high").content)

        assertRequestPairs("v1/chat/completions", bearer = true)
        val bodies = requests.map { it.body as ChatCompletionRequest }
        assertEquals(listOf("low", "high"), bodies.map { it.reasoning_effort })
        assertEquals(listOf(config.effectiveModel, config.effectiveModel), bodies.map { it.model })
        assertEquals(bodies[0].messages, bodies[1].messages)
        assertEquals("two", provider.apiKey)
        assertEquals(config.baseUrl, provider.baseUrl)
    }

    @Test fun anthropicRequestsPairFactorySelectedAddressCredentialsHeadersAndEndpointReasoning() = runBlocking<Unit> {
        val api = mockk<AnthropicApi>()
        val config = config(ProviderType.ANTHROPIC, "claude-opus-4-7")
        coEvery { api.createMessage(any(), any(), any(), any(), any()) } coAnswers {
            capture(firstArg(), secondArg(), arg(3), arg(4))
            AnthropicMessageResponse("id", "message", "assistant", listOf(AnthropicContentBlock("text", "ok")),
                config.effectiveModel, "end_turn", null, usage = AnthropicUsage(2, 1))
        }
        val provider = factory(anthropic = api).create(config, "session")
        learnEndpointCapabilities(provider)

        assertEquals("ok", provider.complete("system", listOf(AgentMessage.UserMessage(content = "hello")),
            reasoningEffort = "high").content)

        assertRequestPairs("v1/messages")
        val bodies = requests.map { it.body as AnthropicMessageRequest }
        assertEquals(listOf("low", "high"), bodies.map { it.output_config?.effort })
        assertEquals(listOf(config.effectiveModel, config.effectiveModel), bodies.map { it.model })
        assertEquals(bodies[0].messages, bodies[1].messages)
        assertEquals(8192, bodies[1].max_tokens)
        assertEquals("two", provider.apiKey)
        assertEquals(config.baseUrl, provider.baseUrl)
    }

    @Test fun geminiRequestsPairFactorySelectedAddressCredentialsHeadersAndEndpointReasoning() = runBlocking<Unit> {
        val api = mockk<GeminiApi>()
        val config = config(ProviderType.GEMINI, "gemini-3-flash-preview")
        coEvery { api.generateContent(any(), any(), any(), any()) } coAnswers {
            capture(firstArg(), secondArg(), arg(2), arg(3))
            JsonParser.parseString("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""").asJsonObject
        }
        val provider = factory(gemini = api).create(config, "session")
        learnEndpointCapabilities(provider)

        assertEquals("ok", provider.complete("system", listOf(AgentMessage.UserMessage(content = "hello")),
            reasoningEffort = "high").content)

        assertRequestPairs("v1beta/models/${config.effectiveModel}:generateContent")
        val bodies = requests.map { it.body as Map<*, *> }
        val generations = bodies.map { it["generationConfig"] as Map<*, *> }
        assertEquals(listOf("low", "high"), generations.map { (it["thinkingConfig"] as Map<*, *>)["thinkingLevel"] })
        assertEquals(bodies[0]["contents"], bodies[1]["contents"])
        assertEquals(listOf(8192, 8192), generations.map { it["maxOutputTokens"] })
        assertEquals("two", provider.apiKey)
        assertEquals(config.baseUrl, provider.baseUrl)
    }
}
