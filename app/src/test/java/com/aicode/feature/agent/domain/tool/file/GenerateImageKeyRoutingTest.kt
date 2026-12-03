package com.aicode.feature.agent.domain.tool.file

import android.app.Application
import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.ChatCompletionResponse
import com.aicode.feature.agent.data.remote.openai.Choice
import com.aicode.feature.agent.data.remote.openai.OpenAIChatMessage
import com.aicode.feature.agent.data.remote.openai.ImageGenerationResponse
import com.aicode.feature.agent.data.remote.openai.ImageGenerationResult
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ImageGenModelSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.KeyRotationStrategy
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.google.gson.JsonObject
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class GenerateImageKeyRoutingTest {
    private val files = mockk<FileAccessProvider>()
    private val settings = mockk<ImageGenModelSettingsRepository>()
    private val providers = mockk<AIProviderRepository>()
    private val openai = mockk<OpenAIApi>()
    private val gemini = mockk<GeminiApi>()
    private val http = mockk<OkHttpClient>()
    private val rotator = spyk(ProviderKeyRotator())
    private val requests = mutableListOf<Request>()
    private var onApi: suspend () -> Unit = {}
    private val limiter = ProviderRequestConcurrencyLimiter()
    private val tool = GenerateImageTool(files, settings, providers, openai, gemini, http, rotator, limiter)
    private var failure: Exception? = null
    private var config = AIProviderConfig(
        id = "image-fixture", name = "Synthetic image", type = ProviderType.OPENAI,
        apiKey = "fake-single", baseUrl = "https://default.example.test/gateway", defaultModel = "gpt-image-1",
        multiKeyEnabled = true, keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN,
        apiKeys = listOf(
            ProviderKey("fake-first", baseUrl = "https://first.example.test/a"),
            ProviderKey("fake-second", baseUrl = "https://second.example.test/b")
        ),
        customHeaders = mapOf("X-Fake-Key" to "{{API_KEY}}", "X-Fake-Session" to "{{SESSION_ID}}")
    )
    private val sessionId = "image-session"
    private val context = AgentContext(null, null, "/fixture/workspace", null, sessionId = sessionId)

    @Before
    fun prepare() {
        mockkObject(FileLogger, AILogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { AILogger.logRequest(any(), any(), any(), any(), any(), any()) } returns 1
        every { AILogger.logResponse(any(), any(), any(), any()) } returns Unit
        every { AILogger.logError(any(), any(), any(), any()) } returns Unit
        coEvery { settings.getImageGenProviderId() } answers { config.id }
        coEvery { settings.getImageGenModel() } answers { config.defaultModel }
        coEvery { providers.getProviderById(any()) } answers { config }
        coEvery { openai.createImage(any(), any(), any(), any()) } coAnswers {
            requests += Request("images", firstArg(), secondArg(), thirdArg())
            onApi()
            failure?.let { throw it }
            ImageGenerationResponse()
        }
        coEvery { gemini.createInteraction(any(), any(), any(), any()) } coAnswers {
            requests += Request("interactions", firstArg(), secondArg(), thirdArg())
            onApi()
            failure?.let { throw it }
            JsonObject()
        }
        coEvery { gemini.generateContent(any(), any(), any(), any()) } coAnswers {
            requests += Request("generateContent", firstArg(), secondArg(), thirdArg())
            onApi()
            failure?.let { throw it }
            JsonObject()
        }
    }

    @After
    fun release() {
        try {
            verify { http wasNot Called }
        } finally {
            unmockkObject(FileLogger, AILogger)
        }
    }

    @Test
    fun openaiUsesActiveSessionKeyAddressAndMatchingHeaderPlaceholders() = runTest {
        rotator.activeKey(config, "earlier-session")
        execute()
        assertRequest("images", "https://second.example.test/b/v1/images/generations", "fake-second")
    }

    @Test
    fun emptyOverrideFallsBackToDefaultForTheSelectedKey() = runTest {
        config = config.copy(apiKey = "", apiKeys = listOf(ProviderKey("fake-first", baseUrl = " ")))
        execute()
        assertRequest("images", "https://default.example.test/gateway/v1/images/generations", "fake-first")
    }

    @Test
    fun disabledMultiKeyUsesSingleKeyAndProviderAddress() = runTest {
        config = config.copy(multiKeyEnabled = false)
        execute()
        assertRequest("images", "https://default.example.test/gateway/v1/images/generations", "fake-single")
    }

    @Test
    fun openaiFullUrlIsNotAppendedAndSuccessfulImageStillPersistsOnce() = runTest {
        config = config.copy(useFullUrl = true)
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Y9Zl1sAAAAASUVORK5CYII="
        coEvery { openai.createImage(any(), any(), any(), any()) } coAnswers {
            requests += Request("images", firstArg(), secondArg(), thirdArg())
            ImageGenerationResponse(data = listOf(ImageGenerationResult(b64_json = png)))
        }
        every { files.writeBytes(any(), any(), any()) } returns Unit
        every { files.toDisplayPath(any()) } answers { firstArg() }
        every { files.copyToLocal(any()) } returns File("/fixture/generated.png")
        val result = execute(outputPath = "/fixture/output.png")
        assertTrue(result is ToolResult.Success)
        assertEquals(1, (result as ToolResult.Success).images.size)
        assertRequest("images", "https://first.example.test/a", "fake-first")
        verify(exactly = 1) { files.writeBytes("/fixture/output.png", any(), overwrite = true) }
    }

    @Test
    fun geminiGenerateContentKeepsProtocolAndUsesActiveKeyAddress() = runTest {
        config = config.copy(type = ProviderType.GEMINI, defaultModel = "fake-image", useResponseApi = false)
        rotator.activeKey(config, "earlier-session")
        execute()
        assertRequest("generateContent", "https://second.example.test/b/v1beta/models/fake-image:generateContent", "fake-second")
        coVerify(exactly = 0) { gemini.createInteraction(any(), any(), any(), any()) }
    }

    @Test
    fun geminiInteractionsKeepsProtocolAndUsesActiveKeyAddress() = runTest {
        config = config.copy(type = ProviderType.GEMINI, defaultModel = "fake-image", useResponseApi = true)
        rotator.activeKey(config, "earlier-session")
        execute()
        assertRequest("interactions", "https://second.example.test/b/v1beta/interactions", "fake-second")
        coVerify(exactly = 0) { gemini.generateContent(any(), any(), any(), any()) }
    }

    @Test
    fun geminiFullUrlIsUsedAsConfiguredForEitherProtocol() = runTest {
        for (interactions in listOf(false, true)) {
            requests.clear()
            config = config.copy(type = ProviderType.GEMINI, defaultModel = "fake-image", useFullUrl = true, useResponseApi = interactions)
            execute()
            assertRequest(if (interactions) "interactions" else "generateContent", "https://first.example.test/a", "fake-first")
        }
    }

    @Test
    fun openaiAuthenticationFailureReportsCooldownWithoutResending() = runTest {
        assertSingleFailure("images")
    }

    @Test
    fun geminiInteractionsFailureReportsCooldownWithoutChangingProtocol() = runTest {
        config = config.copy(type = ProviderType.GEMINI, defaultModel = "fake-image", useResponseApi = true)
        assertSingleFailure("interactions")
    }

    @Test
    fun geminiGenerateContentFailureReportsCooldownWithoutChangingProtocol() = runTest {
        config = config.copy(type = ProviderType.GEMINI, defaultModel = "fake-image", useResponseApi = false)
        assertSingleFailure("generateContent")
    }

    @Test
    fun invalidOverrideFailsBeforeAnyGenerationRequestForEveryRoute() = runTest {
        for ((type, interactions) in listOf(ProviderType.OPENAI to false, ProviderType.GEMINI to false, ProviderType.GEMINI to true)) {
            config = config.copy(type = type, useResponseApi = interactions,
                apiKeys = listOf(ProviderKey("fake-invalid", baseUrl = "ftp://invalid.example.test/")))
            val result = execute()
            assertTrue(result is ToolResult.Error)
            assertEquals("IMAGE_GEN_FAILED", (result as ToolResult.Error).code)
            assertEquals("Invalid provider key base URL", result.message)
        }
        assertTrue(requests.isEmpty())
        verify(exactly = 0) { rotator.reportEntryFailure(any(), any(), any(), any()) }
        verify { files wasNot Called }
    }

    @Test
    fun cancellationDoesNotReportKeyFailureOrSendAgain() = runTest {
        val cancelled = CancellationException("Synthetic cancellation")
        failure = cancelled
        val caught = runCatching { execute() }.exceptionOrNull()
        assertEquals(CancellationException::class.java, caught?.javaClass)
        assertEquals(cancelled.message, caught?.message)
        assertTrue(generateSequence(caught) { it.cause }.any { it === cancelled })
        assertEquals(1, requests.size)
        verify(exactly = 0) { rotator.reportEntryFailure(any(), any(), any(), any()) }
        verify { files wasNot Called }
    }

    @Test(timeout = 15_000)
    fun allGenerationRoutesShareFactoryChatPermitAndDoNotLockTwice() = runBlocking(Dispatchers.IO) {
        val metadata = mockk<ModelMetadataService>()
        val general = mockk<GeneralSettingsRepository>()
        coEvery { metadata.resolve(any(), any(), any()) } coAnswers { ModelMetadata(thirdArg(), contextTokens = 4096) }
        coEvery { general.firstByteTimeoutMs() } returns 0
        coEvery { general.streamIdleTimeoutMs() } returns 0
        coEvery { general.maxNetworkRetries() } returns 0
        coEvery { general.speedTier() } returns SpeedTier.STANDARD
        coEvery { openai.createChatCompletion(any(), any(), any(), any()) } coAnswers {
            requests += Request("chat", firstArg(), secondArg(), thirdArg())
            onApi()
            ChatCompletionResponse("id", "chat.completion", 0, "chat-model",
                listOf(Choice(0, OpenAIChatMessage("assistant", "ok"), null, "stop")), null)
        }
        val factory = ProviderInstanceFactory(openai, mockk(), gemini, metadata, general, rotator, limiter,
            webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
            httpHooks = javax.inject.Provider { mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true) })
        for ((type, responses) in listOf(ProviderType.OPENAI to false, ProviderType.GEMINI to false, ProviderType.GEMINI to true)) {
            requests.clear()
            config = config.copy(id = "limited-${type.name}-$responses", type = type,
                useResponseApi = responses, maxConcurrentRequests = 1)
            val finishChat = CompletableDeferred<Unit>()
            onApi = { if (requests.size == 1) finishChat.await() }
            val chat = factory.create(config.copy(selectedModel = "chat-model"), "factory-chat")
            val chatResult = async(start = CoroutineStart.UNDISPATCHED) { chat.complete("", emptyList()) }
            assertEquals(1, requests.size)
            val imageResult = async(start = CoroutineStart.UNDISPATCHED) { execute() }
            assertFalse(imageResult.isCompleted)
            assertEquals(1, requests.size)
            finishChat.complete(Unit)
            chatResult.await()
            assertTrue(imageResult.await() is ToolResult.Error)
            assertEquals(2, requests.size)
            assertEquals(if (type == ProviderType.OPENAI) "images" else if (responses) "interactions" else "generateContent",
                requests.last().route)
        }
    }

    private suspend fun assertSingleFailure(route: String) {
        rotator.activeKey(config, "earlier-session")
        failure = HttpException(Response.error<Any>(401, "{}".toResponseBody("application/json".toMediaType())))
        val result = execute()
        assertTrue(result is ToolResult.Error)
        assertEquals("IMAGE_GEN_FAILED", (result as ToolResult.Error).code)
        assertEquals(1, requests.size)
        assertEquals(route, requests.single().route)
        val expectedPath = when (route) {
            "interactions" -> "v1beta/interactions"
            "generateContent" -> "v1beta/models/fake-image:generateContent"
            else -> "v1/images/generations"
        }
        assertRequest(route, "https://second.example.test/b/$expectedPath", "fake-second")
        verify(exactly = 1) { rotator.reportEntryFailure(config.id, sessionId, config.apiKeys[1].id, emptySet()) }
        assertEquals("fake-first", rotator.currentKey(config))
        verify { files wasNot Called }
    }

    private suspend fun execute(outputPath: String? = null): ToolResult {
        val args = mutableMapOf("prompt" to JsonPrimitive("Synthetic image prompt"))
        if (outputPath != null) args["output_path"] = JsonPrimitive(outputPath)
        return tool.executeWithContext(args, context)
    }

    private fun assertRequest(route: String, url: String, apiKey: String) {
        assertEquals(1, requests.size)
        val request = requests.single()
        assertEquals(route, request.route)
        assertEquals(url, request.url)
        assertEquals(if (route == "images") "Bearer $apiKey" else apiKey, request.authorization)
        assertEquals(mapOf("X-Fake-Key" to apiKey, "X-Fake-Session" to sessionId), request.headers)
    }

    private data class Request(val route: String, val url: String, val authorization: String, val headers: Map<String, String>)
}
