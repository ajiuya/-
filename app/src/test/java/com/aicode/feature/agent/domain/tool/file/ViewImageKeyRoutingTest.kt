package com.aicode.feature.agent.domain.tool.file

import android.app.Application
import android.graphics.Bitmap
import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageResponse
import com.aicode.feature.agent.data.remote.anthropic.AnthropicUsage
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.ChatCompletionResponse
import com.aicode.feature.agent.data.remote.openai.Choice
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.data.remote.openai.OpenAIChatMessage
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AnthropicAdapter
import com.aicode.feature.agent.domain.provider.OpenAIAdapter
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.data.repository.VisionModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.KeyRotationStrategy
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.google.gson.JsonParser
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class ViewImageKeyRoutingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val files = mockk<FileAccessProvider>()
    private val visionStore = mockk<VisionSessionStore>(relaxed = true)
    private val providers = mockk<AIProviderRepository>()
    private val defaults = mockk<DefaultModelSettingsRepository>()
    private val general = mockk<GeneralSettingsRepository>()
    private val vision = mockk<VisionModelSettingsRepository>()
    private val metadata = mockk<ModelMetadataService>()
    private val sessions = mockk<SessionUseCase>()
    private val records = mockk<LlmCallRecordDao>()
    private val openai = mockk<OpenAIApi>()
    private val anthropic = mockk<AnthropicApi>()
    private val gemini = mockk<GeminiApi>()
    private val rotator = ProviderKeyRotator()
    private val limiter = ProviderRequestConcurrencyLimiter()
    private val requests = mutableListOf<Request>()
    private var onApi: suspend () -> Unit = {}
    private val callRecords = mutableListOf<LlmCallRecordEntity>()
    private val snapshots = mutableMapOf<String, AIProviderConfig>()
    private val sessionId = "vision-chat"
    private var boundSession: ChatSessionEntity? = null
    private var defaultId = ""
    private var visionId = "vision-fixture"
    private var visionModel = "fake-vision-model"
    private var supportsVision = false
    private val config = AIProviderConfig(
        id = "vision-fixture", name = "Synthetic vision", type = ProviderType.OPENAI,
        apiKey = "", baseUrl = "https://default.example.test/base", defaultModel = "fake-vision-model",
        multiKeyEnabled = true, keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN,
        apiKeys = listOf(
            ProviderKey("fake-first", baseUrl = "https://first.example.test/a"),
            ProviderKey("fake-second", baseUrl = "https://second.example.test/b")
        ),
        customHeaders = mapOf("X-Fake-Key" to "{{API_KEY}}", "X-Fake-Session" to "{{SESSION_ID}}")
    )
    private lateinit var tool: ViewImageTool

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
        snapshots[config.id] = config
        coEvery { providers.getProviderById(any()) } answers { snapshots[firstArg<String>()] }
        coEvery { defaults.getDefaultProviderId() } answers { defaultId }
        coEvery { defaults.getDefaultModel() } returns "fake-default-model"
        coEvery { vision.getVisionProviderId() } answers { visionId }
        coEvery { vision.getVisionModel() } answers { visionModel }
        coEvery { sessions.getSessionById(any()) } answers { boundSession }
        coEvery { metadata.resolve(any(), any(), any()) } answers {
            ModelMetadata(id = thirdArg(), contextTokens = 4096, outputTokens = 8192,
                supportsVision = supportsVision, supportsCustomTemperature = true)
        }
        coEvery { general.firstByteTimeoutMs() } returns 13_000L
        coEvery { general.streamIdleTimeoutMs() } returns 19_000L
        coEvery { general.maxNetworkRetries() } returns 0
        coEvery { general.speedTier() } returns SpeedTier.FAST
        coEvery { visionStore.load("known-vision") } returns listOf(AgentMessage.UserMessage(content = "Synthetic history"))
        coEvery { records.insert(any()) } answers { callRecords += firstArg<LlmCallRecordEntity>() }
        every { files.toDisplayPath(any()) } answers { firstArg() }
        coEvery { openai.createChatCompletion(any(), any(), any(), any()) } coAnswers {
            requests += Request("openai", firstArg(), secondArg(), thirdArg(), arg<com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest>(3).model)
            onApi()
            ChatCompletionResponse("fake", "chat.completion", 0, arg<com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest>(3).model,
                listOf(Choice(0, OpenAIChatMessage("assistant", "Synthetic vision response"), null, "stop")), null)
        }
        coEvery { anthropic.createMessage(any(), any(), any(), any(), any()) } coAnswers {
            val model = arg<com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest>(4).model
            requests += Request("anthropic", firstArg(), secondArg(), arg(3), model)
            onApi()
            AnthropicMessageResponse("fake", "message", "assistant", listOf(AnthropicContentBlock("text", text = "Synthetic vision response")),
                model, "end_turn", null, usage = AnthropicUsage(1, 1))
        }
        coEvery { gemini.generateContent(any(), any(), any(), any()) } coAnswers {
            requests += Request("gemini", firstArg(), secondArg(), thirdArg(), visionModel)
            onApi()
            JsonParser.parseString("""{"candidates":[{"content":{"parts":[{"text":"Synthetic vision response"}]},"finishReason":"STOP"}]}""").asJsonObject
        }
        tool = ViewImageTool(files, visionStore, providers, defaults, general, vision, metadata,
            sessions, records, openai, anthropic, gemini, rotator, limiter, RuntimeEnvironment.getApplication())
    }

    @After
    fun release() {
        unmockkObject(FileLogger, AILogger)
    }

    @Test
    fun dedicatedMultiKeyOnlyVisionUsesActiveSessionKeyAndAddress() = runTest {
        rotator.activeKey(config, "earlier-chat")
        assertTrue(continueVision() is ToolResult.Success)
        assertRequest("openai", "https://second.example.test/b/v1/chat/completions", "fake-second", visionModel)
        assertEquals(config.id, callRecords.single().providerId)
        assertEquals(sessionId, callRecords.single().sessionId)
        assertEquals("vision", callRecords.single().kind)
        assertEquals("success", callRecords.single().status)
        coVerify(exactly = 1) { general.speedTier() }
    }

    @Test
    fun sessionBoundMultiKeyOnlyProviderRetainsBoundModelAndStickyKey() = runTest {
        visionId = ""
        boundSession = ChatSessionEntity(sessionId, "Synthetic chat", 0, 0, providerId = config.id, model = "bound-model")
        rotator.activeKey(config, "earlier-chat")
        repeat(2) { assertTrue(continueVision() is ToolResult.Success) }
        assertEquals(2, requests.size)
        requests.forEach {
            assertEquals("https://second.example.test/b/v1/chat/completions", it.url)
            assertEquals("Bearer fake-second", it.authorization)
            assertEquals("bound-model", it.model)
        }
        assertEquals("fake-first", rotator.activeKey(config, "next-chat"))
    }

    @Test
    fun defaultMultiKeyOnlyProviderIsAvailableWithoutDedicatedVisionSelection() = runTest {
        visionId = ""
        defaultId = config.id
        assertTrue(continueVision() is ToolResult.Success)
        assertRequest("openai", "https://first.example.test/a/v1/chat/completions", "fake-first", "fake-default-model")
    }

    @Test
    fun disabledDedicatedProviderFallsBackToEnabledDefaultSnapshot() = runTest {
        snapshots[config.id] = config.copy(isEnabled = false)
        val fallback = config.copy(id = "fallback", apiKeys = listOf(ProviderKey("fake-fallback", baseUrl = "https://fallback.example.test/root")))
        snapshots[fallback.id] = fallback
        defaultId = fallback.id
        assertTrue(continueVision() is ToolResult.Success)
        assertRequest("openai", "https://fallback.example.test/root/v1/chat/completions", "fake-fallback", "fake-default-model")
        assertEquals(fallback.id, callRecords.single().providerId)
    }

    @Test
    fun emptyOverrideAndDisabledMultiKeyKeepProviderDefaultAddress() = runTest {
        snapshots[config.id] = config.copy(apiKeys = listOf(ProviderKey("fake-first", baseUrl = "  ")))
        assertTrue(continueVision() is ToolResult.Success)
        assertRequest("openai", "https://default.example.test/base/v1/chat/completions", "fake-first", visionModel)
        requests.clear()
        snapshots[config.id] = config.copy(multiKeyEnabled = false, apiKey = "fake-single")
        assertTrue(continueVision() is ToolResult.Success)
        assertRequest("openai", "https://default.example.test/base/v1/chat/completions", "fake-single", visionModel)
    }

    @Test
    fun anthropicAndGeminiStandaloneRoutesUseTheirActiveKeyOverride() = runTest {
        for ((type, route, suffix) in listOf(
            Triple(ProviderType.ANTHROPIC, "anthropic", "v1/messages"),
            Triple(ProviderType.GEMINI, "gemini", "v1beta/models/$visionModel:generateContent")
        )) {
            requests.clear()
            val snapshot = config.copy(id = type.name, type = type)
            snapshots[snapshot.id] = snapshot
            visionId = snapshot.id
            rotator.activeKey(snapshot, "earlier-chat")
            assertTrue(continueVision() is ToolResult.Success)
            assertRequest(route, "https://second.example.test/b/$suffix", "fake-second", visionModel)
        }
    }

    @Test
    fun standalonePreservesMetadataTemperatureTimeoutsHeadersAndProviderOptions() = runTest {
        coEvery { general.maxNetworkRetries() } returns 2
        coEvery { metadata.resolve(any(), any(), any()) } answers {
            ModelMetadata(id = thirdArg(), contextTokens = 4096, outputTokens = 8192,
                supportsCustomTemperature = true, supportsReasoning = true,
                reasoningLevels = listOf("low", "high"), reasoningCanDisable = true)
        }
        for (type in ProviderType.entries) {
            val snapshot = config.copy(id = "standalone-${type.name}", type = type, selectedModel = "glm-4.7",
                useFullUrl = true, useResponseApi = true, openaiChatCacheKey = true, anthropicCacheBreakpoints = false,
                maxConcurrentRequests = 2)
            val provider = standalone(snapshot)
            assertEquals("fake-first", provider.apiKey)
            assertEquals("https://first.example.test/a", provider.baseUrl)
            assertEquals("glm-4.7", provider.model)
            assertEquals(snapshot.id, provider.providerId)
            assertSame(limiter, provider.requestConcurrencyLimiter)
            assertEquals(2, provider.maxConcurrentRequests)
            assertEquals(sessionId, provider.logSessionId)
            assertEquals(snapshot.customHeaders, provider.customHeaders)
            assertTrue(provider.useFullUrl)
            assertTrue(provider.useResponseApi)
            assertEquals(8192, provider.maxOutputTokens)
            assertEquals(1.0f, provider.temperature)
            assertNotNull(provider.reasoningCapability)
            assertEquals(13_000L, provider.firstByteTimeoutMs)
            assertEquals(19_000L, provider.streamIdleTimeoutMs)
            assertEquals(2, provider.maxNetworkRetries)
            assertNull(provider.keySwitcher)
            if (provider is OpenAIAdapter) {
                assertTrue(provider.chatCacheKeyEnabled)
                assertEquals(SpeedTier.FAST, provider.speedTierSource())
            }
            if (provider is AnthropicAdapter) assertEquals(false, provider.cacheBreakpointsEnabled)
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun unsupportedTemperatureRemainsAbsentWithAnOverride() = runTest {
        coEvery { metadata.resolve(any(), any(), any()) } answers {
            ModelMetadata(id = thirdArg(), contextTokens = 4096, supportsCustomTemperature = false)
        }
        val provider = standalone(config.copy(selectedModel = "glm-4.7"))
        assertNull(provider.temperature)
        assertEquals("https://first.example.test/a", provider.baseUrl)
        assertNull(provider.keySwitcher)
    }

    @Test
    fun invalidOverrideFailsBeforeAnyVisionRequestForEveryProviderType() = runTest {
        for (type in ProviderType.entries) {
            snapshots[config.id] = config.copy(type = type,
                apiKeys = listOf(ProviderKey("fake-invalid", baseUrl = "ftp://invalid.example.test/")))
            val result = continueVision()
            assertTrue(result is ToolResult.Error)
            assertEquals("VISION_CALL_FAILED", (result as ToolResult.Error).code)
            assertEquals("Invalid provider key base URL", result.message)
        }
        assertTrue(requests.isEmpty())
        assertTrue(callRecords.isEmpty())
        verify { files wasNot Called }
        coVerify(exactly = 0) { visionStore.save(any(), any()) }
    }

    @Test
    fun disabledCandidatesFailBeforeAnyVisionRequestForEveryProviderType() = runTest {
        for (type in ProviderType.entries) {
            for (weight in listOf(0, -1)) {
                val snapshot = config.copy(
                    id = "disabled-${type.name}-$weight",
                    type = type,
                    apiKeys = listOf(ProviderKey("fake-disabled", weight, "https://disabled.example.test/"))
                )
                snapshots[snapshot.id] = snapshot
                visionId = snapshot.id
                val result = continueVision()
                assertTrue(result is ToolResult.Error)
                assertEquals("VISION_CALL_FAILED", (result as ToolResult.Error).code)
            }
        }
        assertTrue(requests.isEmpty())
        assertTrue(callRecords.isEmpty())
        verify { files wasNot Called }
        coVerify(exactly = 0) { visionStore.save(any(), any()) }
    }

    @Test
    fun disabledFirstCandidateIsSkippedWithItsAddressForEveryProviderType() = runTest {
        for ((type, route, suffix) in listOf(
            Triple(ProviderType.OPENAI, "openai", "v1/chat/completions"),
            Triple(ProviderType.ANTHROPIC, "anthropic", "v1/messages"),
            Triple(ProviderType.GEMINI, "gemini", "v1beta/models/$visionModel:generateContent")
        )) {
            requests.clear()
            val snapshot = config.copy(
                id = "enabled-${type.name}",
                type = type,
                apiKeys = listOf(
                    ProviderKey("fake-disabled", 0, "https://disabled.example.test/"),
                    ProviderKey("fake-second", 1, "https://second.example.test/b")
                )
            )
            snapshots[snapshot.id] = snapshot
            visionId = snapshot.id
            assertTrue(continueVision() is ToolResult.Success)
            assertRequest(route, "https://second.example.test/b/$suffix", "fake-second", visionModel)
        }
    }

    @Test
    fun authenticationFailureDoesNotAddImplicitVisionFailoverOrRetry() = runTest {
        coEvery { openai.createChatCompletion(any(), any(), any(), any()) } throws
            HttpException(Response.error<Any>(401, "{}".toResponseBody("application/json".toMediaType())))
        rotator.activeKey(config, "earlier-chat")
        val result = continueVision()
        assertTrue(result is ToolResult.Error)
        assertEquals("VISION_CALL_FAILED", (result as ToolResult.Error).code)
        coVerify(exactly = 1) { openai.createChatCompletion(any(), "Bearer fake-second", any(), any()) }
        assertEquals("fake-second", rotator.currentKey(config))
        assertEquals("error", callRecords.single().status)
    }

    @Test
    fun fiveDirectImagesRemainAvailableForMultiKeyOnlyChatModel() = runTest {
        defaultId = config.id
        supportsVision = true
        val paths = (1..5).map { "/fixture/image-$it.png" }
        val copy = bitmapFile()
        paths.forEach { every { files.copyToLocal(it) } returns copy }
        val result = tool.executeWithContext(mapOf("images" to JsonArray(paths.map(::JsonPrimitive))), context())
        assertTrue(result is ToolResult.Success)
        assertEquals(5, (result as ToolResult.Success).images.size)
        assertEquals(paths, result.images.map { it.path })
        verify(exactly = 5) { files.copyToLocal(any()) }
        assertTrue(requests.isEmpty())
        assertTrue(callRecords.isEmpty())
        verify { visionStore wasNot Called }
    }

    @Test
    fun capturedSourceCancellationAfterCopyNeverReadsReplacementSourceOrCallsVision() = runTest {
        defaultId = config.id
        supportsVision = true
        var current = true
        val replacement = mockk<FileAccessProvider>()
        val copy = bitmapFile()
        val execution = WorkspaceExecutionContext(ExecutionMode.REMOTE_SSH, "synthetic-source", files, null, null,
            checkSource = { if (!current) throw CancellationException("Synthetic source change") })
        every { files.copyToLocal("/fixture/first.png") } answers { current = false; copy }
        val result = runCatching {
            withContext(execution) {
                tool.executeWithContext(mapOf("images" to JsonArray(listOf(
                    JsonPrimitive("/fixture/first.png"), JsonPrimitive("/fixture/second.png")
                ))), context())
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(copy.isFile)
        verify(exactly = 1) { files.copyToLocal(any()) }
        verify(exactly = 0) { files.toDisplayPath(any()) }
        verify { replacement wasNot Called; visionStore wasNot Called }
        assertTrue(requests.isEmpty())
        assertTrue(callRecords.isEmpty())
    }

    @Test
    fun standaloneVisionSharesFactoryChatPermitOnEveryAdapterType() = runTest {
        val factory = ProviderInstanceFactory(openai, anthropic, gemini, metadata, general, rotator, limiter,
            webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
            httpHooks = javax.inject.Provider { mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true) })
        for (type in listOf(ProviderType.OPENAI, ProviderType.ANTHROPIC, ProviderType.GEMINI)) {
            requests.clear()
            val limited = config.copy(id = "limited-${type.name}", type = type, maxConcurrentRequests = 1)
            snapshots[limited.id] = limited
            visionId = limited.id
            val finishChat = CompletableDeferred<Unit>()
            onApi = { if (requests.size == 1) finishChat.await() }
            val chat = factory.create(limited, "factory-chat")
            val chatResult = async(start = CoroutineStart.UNDISPATCHED) { chat.complete("", emptyList()) }
            assertEquals(1, requests.size)
            val visionResult = async(start = CoroutineStart.UNDISPATCHED) { continueVision() }
            runCurrent()
            assertFalse(visionResult.isCompleted)
            assertEquals(1, requests.size)
            finishChat.complete(Unit)
            assertEquals("Synthetic vision response", chatResult.await().content)
            assertTrue(visionResult.await() is ToolResult.Success)
            assertEquals(2, requests.size)
            assertEquals(limited.id, callRecords.last().providerId)
        }
    }

    private suspend fun continueVision(): ToolResult = tool.executeWithContext(
        mapOf("id" to JsonPrimitive("known-vision"), "prompt" to JsonPrimitive("Synthetic follow-up")), context()
    )

    private fun context() = AgentContext(null, null, "/fixture/workspace", null, sessionId = sessionId)

    private fun assertRequest(route: String, url: String, key: String, model: String) {
        assertEquals(listOf(Request(route, url, if (route == "openai") "Bearer $key" else key,
            mapOf("X-Fake-Key" to key, "X-Fake-Session" to sessionId), model)), requests)
    }

    private suspend fun standalone(snapshot: AIProviderConfig): AIProvider = suspendCoroutineUninterceptedOrReturn { continuation ->
        val method = ViewImageTool::class.java.getDeclaredMethod("createStandaloneProvider", AIProviderConfig::class.java,
            String::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
        try {
            method.invoke(tool, snapshot, sessionId, continuation)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    private fun bitmapFile(): File {
        val file = temporary.newFile()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private data class Request(val route: String, val url: String, val authorization: String, val headers: Map<String, String>, val model: String)
}
