package com.aicode.feature.agent.domain.tool.file

import android.app.Application
import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.KeyRoutingWireFixture
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ImageGenModelSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.data.repository.VisionModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.KeyRotationStrategy
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class KeyEntryAuxiliaryRoutingTest {
    private val files = mockk<FileAccessProvider>()
    private val providers = mockk<AIProviderRepository>()
    private val rotator = spyk(ProviderKeyRotator())
    private val limiter = ProviderRequestConcurrencyLimiter()
    private val http = mockk<OkHttpClient>()
    private val sessionId = "entry-auxiliary-session"
    private val context = AgentContext(null, null, "/fixture/workspace", null, sessionId = sessionId)
    private val prompt = "Synthetic entry image"
    private val imageRoutes = listOf(ProviderType.OPENAI to false, ProviderType.GEMINI to false, ProviderType.GEMINI to true)

    @Before
    fun prepare() {
        mockkObject(FileLogger, AILogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { AILogger.logRequest(any(), any(), any(), any(), any(), any()) } returns 1
        every { AILogger.logResponse(any(), any(), any(), any()) } returns Unit
        every { AILogger.logError(any(), any(), any(), any()) } returns Unit
    }

    @After
    fun release() {
        try {
            verify { http wasNot Called }
        } finally {
            unmockkObject(FileLogger, AILogger)
        }
    }

    @Test(timeout = 30_000)
    fun generationUsesSecondSameTokenEndpointAndPreservesBodyHeadersAndImageFiles() = runBlocking(Dispatchers.IO) {
        for ((type, interactions) in imageRoutes) {
            KeyRoutingWireFixture().use { first ->
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply(imageResponse(type, interactions))).use { second ->
                    val config = config(first, second, type, interactions)
                    assertEquals(config.apiKeys[0], rotator.activeEntry(config, "earlier"))
                    every { files.writeBytes(any(), any(), any()) } returns Unit
                    every { files.toDisplayPath(any()) } answers { firstArg() }
                    every { files.copyToLocal(any()) } returns File("/fixture/generated.png")
                    val result = generate(imageTool(config, first.api(OpenAIApi::class.java), first.api(GeminiApi::class.java)))
                    assertTrue(result is ToolResult.Success)
                    assertEquals(listOf("/fixture/entry-result.png"), (result as ToolResult.Success).images.map { it.path })
                    assertEquals(PNG, result.images.single().base64Data)
                    assertTrue(first.requests().isEmpty())
                    val request = second.requests().single()
                    assertWire(request, imagePath(type, interactions), type)
                    if (type == ProviderType.OPENAI) {
                        assertEquals("gpt-image-1", request.body["model"].asString)
                        assertEquals(prompt, request.body["prompt"].asString)
                        assertEquals(1, request.body["n"].asInt)
                        assertFalse(request.body.has("response_format"))
                    } else if (interactions) {
                        assertEquals("wire-model", request.body["model"].asString)
                        assertEquals(prompt, request.body["input"].asString)
                        assertFalse(request.body["store"].asBoolean)
                    } else {
                        val part = request.body.getAsJsonArray("contents")[0].asJsonObject.getAsJsonArray("parts")[0].asJsonObject
                        assertEquals(prompt, part["text"].asString)
                    }
                }
            }
        }
        verify(exactly = 3) {
            files.writeBytes("/fixture/entry-result.png", match {
                it.contentEquals(java.util.Base64.getDecoder().decode(PNG))
            }, overwrite = true)
        }
        verify(exactly = 0) { rotator.reportEntryFailure(any(), any(), any(), any()) }
    }

    @Test(timeout = 30_000)
    fun generationFailureCoolsOnlySecondEntryAndDoesNotResendPaidRequests() = runBlocking(Dispatchers.IO) {
        for ((type, interactions) in imageRoutes) {
            KeyRoutingWireFixture().use { first ->
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"Synthetic rejection\"}}", 401)).use { second ->
                    val config = config(first, second, type, interactions)
                    rotator.activeEntry(config, "earlier")
                    val result = generate(imageTool(config, first.api(OpenAIApi::class.java), first.api(GeminiApi::class.java)))
                    assertEquals("IMAGE_GEN_FAILED", (result as ToolResult.Error).code)
                    assertTrue(first.requests().isEmpty())
                    assertWire(second.requests().single(), imagePath(type, interactions), type)
                    verify(exactly = 1) { rotator.reportEntryFailure(config.id, sessionId, config.apiKeys[1].id, emptySet()) }
                    assertEquals(config.apiKeys[0], rotator.currentEntry(config))
                    assertEquals(config.apiKeys[0], rotator.activeEntry(config, sessionId))
                    assertEquals(config.apiKeys[0], rotator.activeEntry(config, "later"))
                }
            }
        }
        verify { files wasNot Called }
    }

    @Test(timeout = 15_000)
    fun generationFullUrlsUseSelectedEntryWithoutAppendingAnyProtocolPath() = runBlocking(Dispatchers.IO) {
        for ((type, interactions) in imageRoutes) {
            KeyRoutingWireFixture().use { first ->
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{}")).use { second ->
                    val config = config(first, second, type, interactions).copy(useFullUrl = true)
                    rotator.activeEntry(config, "earlier")
                    generate(imageTool(config, first.api(OpenAIApi::class.java), first.api(GeminiApi::class.java)))
                    assertTrue(first.requests().isEmpty())
                    assertWire(second.requests().single(), "/second", type)
                }
            }
        }
    }

    @Test
    fun generationCancellationNeverReportsFailureOrRebindsSameTokenEntry() = runBlocking(Dispatchers.IO) {
        for ((type, interactions) in imageRoutes) {
            val config = syntheticConfig(type, interactions)
            val openai = mockk<OpenAIApi>()
            val gemini = mockk<GeminiApi>()
            val cancelled = CancellationException("Synthetic generation cancellation")
            coEvery { openai.createImage(any(), any(), any(), any()) } throws cancelled
            coEvery { gemini.createInteraction(any(), any(), any(), any()) } throws cancelled
            coEvery { gemini.generateContent(any(), any(), any(), any()) } throws cancelled
            rotator.activeEntry(config, "earlier")
            val error = runCatching { generate(imageTool(config, openai, gemini)) }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertTrue(generateSequence(error) { it.cause }.any { it === cancelled })
            assertEquals(config.apiKeys[1], rotator.currentEntry(config))
            assertEquals(config.apiKeys[1], rotator.activeEntry(config, sessionId))
            when {
                type == ProviderType.OPENAI -> coVerify(exactly = 1) { openai.createImage(any(), any(), any(), any()) }
                interactions -> coVerify(exactly = 1) { gemini.createInteraction(any(), any(), any(), any()) }
                else -> coVerify(exactly = 1) { gemini.generateContent(any(), any(), any(), any()) }
            }
        }
        verify(exactly = 0) { rotator.reportEntryFailure(any(), any(), any(), any()) }
        verify { files wasNot Called }
    }

    @Test
    fun unavailableOrInvalidGenerationEntriesDoNotFallBackToFirstAddress() = runBlocking(Dispatchers.IO) {
        for ((type, interactions) in imageRoutes) {
            for (invalidUrl in listOf(false, true)) {
                val config = syntheticConfig(type, interactions).copy(id = "unavailable-$type-$interactions-$invalidUrl", apiKeys = listOf(
                    ProviderKey(TOKEN, if (invalidUrl) 1 else 0, if (invalidUrl) "ftp://127.0.0.1/invalid" else "http://127.0.0.1:18021/disabled")
                ))
                val openai = mockk<OpenAIApi>()
                val gemini = mockk<GeminiApi>()
                val result = generate(imageTool(config, openai, gemini))
                assertEquals("IMAGE_GEN_FAILED", (result as ToolResult.Error).code)
                if (invalidUrl) assertEquals("Invalid provider key base URL", result.message)
                verify { openai wasNot Called; gemini wasNot Called }
            }
        }
        verify(exactly = 0) { rotator.reportEntryFailure(any(), any(), any(), any()) }
        verify { files wasNot Called }
    }

    @Test(timeout = 30_000)
    fun standaloneVisionUsesSecondSameTokenEntryAndRetainsSnapshotWithoutSwitcher() = runBlocking(Dispatchers.IO) {
        for (type in ProviderType.entries) {
            KeyRoutingWireFixture().use { first ->
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply(visionResponse(type))).use { second ->
                    val config = config(first, second, type).copy(defaultModel = "wire-model", selectedModel = "wire-model", maxConcurrentRequests = 2)
                    rotator.activeEntry(config, "earlier")
                    val tool = visionTool(config, first.api(OpenAIApi::class.java), first.api(AnthropicApi::class.java), first.api(GeminiApi::class.java))
                    assertTrue(continueVision(tool) is ToolResult.Success)
                    assertTrue(first.requests().isEmpty())
                    val path = when (type) {
                        ProviderType.OPENAI -> "/second/v1/chat/completions"
                        ProviderType.ANTHROPIC -> "/second/v1/messages"
                        ProviderType.GEMINI -> "/second/v1beta/models/wire-model:generateContent"
                    }
                    val request = second.requests().single()
                    assertWire(request, path, type)
                    assertTrue(request.body.toString().contains("Synthetic vision history"))
                    assertTrue(request.body.toString().contains("Synthetic follow-up"))
                    if (type != ProviderType.GEMINI) assertEquals("wire-model", request.body["model"].asString)
                    val standalone = standalone(tool, config)
                    assertEquals(config.apiKeys[1], standalone.keyEntry)
                    assertEquals(TOKEN, standalone.apiKey)
                    assertEquals(config.apiKeys[1].baseUrl, standalone.baseUrl)
                    assertSame(limiter, standalone.requestConcurrencyLimiter)
                    assertEquals(2, standalone.maxConcurrentRequests)
                    assertEquals(config.customHeaders, standalone.customHeaders)
                    assertNull(standalone.keySwitcher)
                    assertEquals(config.apiKeys[0], rotator.activeEntry(config, "later"))
                }
            }
        }
        verify { files wasNot Called }
    }

    @Test(timeout = 30_000)
    fun standaloneVisionRejectionDoesNotSwitchOrCoolSameTokenEntries() = runBlocking(Dispatchers.IO) {
        for (type in ProviderType.entries) {
            KeyRoutingWireFixture().use { first ->
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"Synthetic rejection\"}}", 401)).use { second ->
                    val config = config(first, second, type).copy(defaultModel = "wire-model", selectedModel = "wire-model")
                    rotator.activeEntry(config, "earlier")
                    val tool = visionTool(config, first.api(OpenAIApi::class.java), first.api(AnthropicApi::class.java), first.api(GeminiApi::class.java))
                    assertEquals("VISION_CALL_FAILED", (continueVision(tool) as ToolResult.Error).code)
                    assertTrue(first.requests().isEmpty())
                    assertEquals(1, second.requests().size)
                    assertEquals(config.apiKeys[1], rotator.currentEntry(config))
                    assertEquals(config.apiKeys[1], rotator.activeEntry(config, sessionId))
                }
            }
        }
        verify(exactly = 0) { rotator.reportEntryFailure(any(), any(), any(), any()) }
        verify { files wasNot Called }
    }

    @Test
    fun standaloneVisionCancellationKeepsEntryWithoutCooldownOrImplicitRetry() = runBlocking(Dispatchers.IO) {
        for (type in ProviderType.entries) {
            val config = syntheticConfig(type, false)
            val openai = mockk<OpenAIApi>()
            val anthropic = mockk<AnthropicApi>()
            val gemini = mockk<GeminiApi>()
            val cancelled = CancellationException("Synthetic vision cancellation")
            coEvery { openai.createChatCompletion(any(), any(), any(), any()) } throws cancelled
            coEvery { anthropic.createMessage(any(), any(), any(), any(), any()) } throws cancelled
            coEvery { gemini.generateContent(any(), any(), any(), any()) } throws cancelled
            rotator.activeEntry(config, "earlier")
            val error = runCatching { continueVision(visionTool(config, openai, anthropic, gemini)) }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertTrue(generateSequence(error) { it.cause }.any { it === cancelled })
            assertEquals(config.apiKeys[1], rotator.currentEntry(config))
            when (type) {
                ProviderType.OPENAI -> coVerify(exactly = 1) { openai.createChatCompletion(any(), any(), any(), any()) }
                ProviderType.ANTHROPIC -> coVerify(exactly = 1) { anthropic.createMessage(any(), any(), any(), any(), any()) }
                ProviderType.GEMINI -> coVerify(exactly = 1) { gemini.generateContent(any(), any(), any(), any()) }
            }
        }
        verify(exactly = 0) { rotator.reportEntryFailure(any(), any(), any(), any()) }
        verify { files wasNot Called }
    }

    private fun imageTool(config: AIProviderConfig, openai: OpenAIApi, gemini: GeminiApi): GenerateImageTool {
        val settings = mockk<ImageGenModelSettingsRepository>()
        coEvery { settings.getImageGenProviderId() } returns config.id
        coEvery { settings.getImageGenModel() } returns config.effectiveModel
        coEvery { providers.getProviderById(config.id) } returns config
        return GenerateImageTool(files, settings, providers, openai, gemini, http, rotator, limiter)
    }

    private fun visionTool(config: AIProviderConfig, openai: OpenAIApi, anthropic: AnthropicApi, gemini: GeminiApi): ViewImageTool {
        val defaults = mockk<DefaultModelSettingsRepository>()
        val general = mockk<GeneralSettingsRepository>()
        val vision = mockk<VisionModelSettingsRepository>()
        val metadata = mockk<ModelMetadataService>()
        val sessions = mockk<SessionUseCase>()
        val store = mockk<VisionSessionStore>(relaxed = true)
        coEvery { providers.getProviderById(config.id) } returns config
        coEvery { defaults.getDefaultProviderId() } returns ""
        coEvery { defaults.getDefaultModel() } returns ""
        coEvery { vision.getVisionProviderId() } returns config.id
        coEvery { vision.getVisionModel() } returns "wire-model"
        coEvery { sessions.getSessionById(any()) } returns null
        coEvery { metadata.resolve(any(), any(), any()) } answers { ModelMetadata(thirdArg(), contextTokens = 4096, supportsVision = false) }
        coEvery { general.firstByteTimeoutMs() } returns 0L
        coEvery { general.streamIdleTimeoutMs() } returns 0L
        coEvery { general.maxNetworkRetries() } returns 0
        coEvery { general.speedTier() } returns SpeedTier.STANDARD
        coEvery { store.load("known-vision") } returns listOf(AgentMessage.UserMessage(content = "Synthetic vision history"))
        return ViewImageTool(files, store, providers, defaults, general, vision, metadata, sessions,
            mockk<LlmCallRecordDao>(relaxed = true), openai, anthropic, gemini, rotator, limiter, RuntimeEnvironment.getApplication())
    }

    private suspend fun generate(tool: GenerateImageTool): ToolResult = tool.executeWithContext(
        mapOf("prompt" to JsonPrimitive(prompt), "output_path" to JsonPrimitive("/fixture/entry-result.png")), context
    )

    private suspend fun continueVision(tool: ViewImageTool): ToolResult = tool.executeWithContext(
        mapOf("id" to JsonPrimitive("known-vision"), "prompt" to JsonPrimitive("Synthetic follow-up")), context
    )

    private suspend fun standalone(tool: ViewImageTool, config: AIProviderConfig): AIProvider = suspendCoroutineUninterceptedOrReturn { continuation ->
        val method = ViewImageTool::class.java.getDeclaredMethod("createStandaloneProvider", AIProviderConfig::class.java,
            String::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
        try {
            method.invoke(tool, config, sessionId, continuation)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    private fun config(first: KeyRoutingWireFixture, second: KeyRoutingWireFixture, type: ProviderType, interactions: Boolean = false) =
        syntheticConfig(type, interactions).copy(apiKeys = listOf(
            ProviderKey(TOKEN, baseUrl = first.baseUrl + "first"), ProviderKey(TOKEN, baseUrl = second.baseUrl + "second")
        ))

    private fun syntheticConfig(type: ProviderType, interactions: Boolean) = AIProviderConfig(
        id = "entry-auxiliary-$type-$interactions", name = "Synthetic entry auxiliary", type = type,
        apiKey = "fake-single", baseUrl = "http://127.0.0.1:18020/default", defaultModel = if (type == ProviderType.OPENAI) "gpt-image-1" else "wire-model",
        multiKeyEnabled = true, keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN, useResponseApi = interactions,
        apiKeys = listOf(ProviderKey(TOKEN, baseUrl = "http://127.0.0.1:18021/first"), ProviderKey(TOKEN, baseUrl = "http://127.0.0.1:18022/second")),
        customHeaders = mapOf("X-Fake-Key" to "{{API_KEY}}", "X-Fake-Session" to "{{SESSION_ID}}")
    )

    private fun assertWire(request: KeyRoutingWireFixture.RecordedRequest, path: String, type: ProviderType) {
        assertEquals("POST", request.method)
        assertEquals(path, request.path)
        val authHeader = when (type) {
            ProviderType.OPENAI -> "authorization"
            ProviderType.ANTHROPIC -> "x-api-key"
            ProviderType.GEMINI -> "x-goog-api-key"
        }
        assertEquals(if (type == ProviderType.OPENAI) "Bearer $TOKEN" else TOKEN, request.headers[authHeader])
        assertEquals(TOKEN, request.headers["x-fake-key"])
        assertEquals(sessionId, request.headers["x-fake-session"])
        assertFalse(request.body.toString().contains(TOKEN))
    }

    private fun imagePath(type: ProviderType, interactions: Boolean) = when {
        type == ProviderType.OPENAI -> "/second/v1/images/generations"
        interactions -> "/second/v1beta/interactions"
        else -> "/second/v1beta/models/wire-model:generateContent"
    }

    private fun imageResponse(type: ProviderType, interactions: Boolean) = when {
        type == ProviderType.OPENAI -> """{"data":[{"b64_json":"$PNG"}]}"""
        interactions -> """{"status":"completed","steps":[{"type":"model_output","content":[{"type":"image","data":"$PNG","mime_type":"image/png"}]}]}"""
        else -> """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"image/png","data":"$PNG"}}]}}]}"""
    }

    private fun visionResponse(type: ProviderType) = when (type) {
        ProviderType.OPENAI -> """{"id":"fake","object":"chat.completion","created":0,"model":"wire-model","choices":[{"index":0,"message":{"role":"assistant","content":"Synthetic vision response"},"finish_reason":"stop"}]}"""
        ProviderType.ANTHROPIC -> """{"id":"fake","type":"message","role":"assistant","model":"wire-model","content":[{"type":"text","text":"Synthetic vision response"}],"stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}"""
        ProviderType.GEMINI -> """{"candidates":[{"content":{"parts":[{"text":"Synthetic vision response"}]},"finishReason":"STOP"}]}"""
    }

    private companion object {
        const val TOKEN = "fake-shared-entry-token"
        const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Y9Zl1sAAAAASUVORK5CYII="
    }
}
