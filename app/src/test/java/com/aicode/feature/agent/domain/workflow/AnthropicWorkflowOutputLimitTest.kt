package com.aicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AnthropicAdapter
import com.aicode.feature.agent.domain.provider.KeyRoutingWireFixture
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.plugin.runtime.PluginHookDispatcher
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.google.gson.JsonObject
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.util.concurrent.atomic.AtomicReference

class AnthropicWorkflowOutputLimitTest {
    private companion object {
        const val BUDGET_ERROR = "Insufficient output budget for the selected thinking level"
        val ADAPTIVE = ModelMetadata(
            id = "claude-sonnet-5-5", contextTokens = 1_000_000, outputTokens = 128_000,
            supportsTools = true, supportsVision = true, supportsReasoning = true,
            reasoningLevels = listOf("low", "medium", "high", "xhigh", "max")
        )
        val TRADITIONAL = ModelMetadata(
            id = "claude-sonnet-4-5", contextTokens = 200_000, outputTokens = 64_000,
            supportsTools = true, supportsVision = true, supportsReasoning = true,
            reasoningBudgetMin = 1_024
        )

        fun reply(stopReason: String = "end_turn", inputTokens: Int = 100) = KeyRoutingWireFixture.Reply(
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":$inputTokens}}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"done\"}}\n\n" +
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"$stopReason\"},\"usage\":{\"output_tokens\":5}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n",
            streaming = true
        )
    }

    @Before
    fun prepare() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        mockkObject(FileLogger)
        every { FileLogger.memoryCheckpoint(any(), any(), any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun cleanup() {
        unmockkObject(FileLogger)
        unmockkStatic(SystemClock::class)
    }

    private class Fixture(api: AnthropicApi, apiBaseUrl: String, initialMetadata: ModelMetadata = ADAPTIVE) {
        private val providers = mockk<AIProviderRepository>()
        private val factory = mockk<ProviderInstanceFactory>()
        private val prompts = mockk<SystemPromptProvider>()
        val compactor = mockk<ContextCompactor>()
        private val metadataService = mockk<ModelMetadataService>()
        private val compactionSettings = mockk<CompactionModelSettingsRepository>()
        private val defaults = mockk<DefaultModelSettingsRepository>()
        private val sessions = mockk<SessionUseCase>()
        private val records = mockk<LlmCallRecordDao>()
        val recovery = mockk<RecoveryRepository>(relaxed = true)
        val statistics = mutableListOf<LlmCallRecordEntity>()
        val adapters = mutableListOf<AnthropicAdapter>()
        val compactionOutputLimits = mutableListOf<Int?>()
        val compactionInputs = mutableListOf<Int>()
        private val configurations = mutableMapOf<String, AIProviderConfig>()
        private val metadata = mutableMapOf<Pair<String, String>, ModelMetadata>()
        private val reusable = mutableMapOf<Pair<String, String>, AnthropicAdapter>()
        var providerId = "provider"
        var model = initialMetadata.id
        var retries = 0
        var compact: (List<AgentMessage>) -> CompactionResult = { CompactionResult(it, compacted = false) }
        var beforeCompaction: () -> Unit = {}
        val context = AgentContext(
            currentFile = null, selectedCode = null, projectRoot = "/project", language = null,
            sessionId = "session", inputMessageId = "input"
        )
        val workflow = StatefulAgentWorkflow(
            toolRegistry = mockk(),
            aiProviderRepository = providers,
            providerFactory = factory,
            promptProvider = prompts,
            permissionManager = mockk(),
            policyEngine = mockk(),
            contextCompactor = compactor,
            toolOutputStore = mockk(),
            modelMetadataService = metadataService,
            compactionModelSettingsRepository = compactionSettings,
            titleModelSettingsRepository = mockk(),
            defaultModelSettingsRepository = defaults,
            generalSettingsRepository = mockk(relaxed = true),
            sessionUseCase = sessions,
            messagePersistenceUseCase = mockk<MessagePersistenceUseCase>(relaxed = true),
            checkpointManager = mockk(relaxed = true),
            llmCallRecordDao = records,
            agentNotificationCenter = AgentNotificationCenter(),
            eventInjector = mockk(),
            fileAccess = mockk(),
            appContext = mockk {
                every { getString(any()) } returns "Deferred until plan approval"
                every { getString(R.string.agent_output_budget_insufficient) } returns BUDGET_ERROR
                every { getString(R.string.agent_llm_call_failed, any<String>()) } answers {
                    "LLM call failed: ${secondArg<Array<*>>().single()}"
                }
            },
            rootCommandManager = mockk(),
            shizukuManager = mockk(),
            recoveryRepository = recovery,
            workspaceExecutionContextFactory = mockk(),
            pluginHooks = mockk<PluginHookDispatcher>(relaxed = true)
        )

        init {
            addModel("provider", initialMetadata)
            every { prompts.build(any()) } returns "system"
            every { compactor.discardCheckpoint(any()) } returns Unit
            coEvery { providers.getProviderById(any()) } answers { configurations[firstArg<String>()] }
            coEvery { sessions.getSessionById("session") } answers {
                ChatSessionEntity(
                    id = "session", title = "test", createdAt = 1L, updatedAt = 1L,
                    providerId = providerId, model = model
                )
            }
            coEvery { defaults.getDefaultProviderId() } returns "provider"
            coEvery { defaults.getDefaultModel() } returns initialMetadata.id
            coEvery { compactionSettings.getCompactionProviderId() } returns ""
            coEvery { metadataService.resolve(any(), any(), any()) } answers {
                metadata.getValue(firstArg<String>() to thirdArg<String>())
            }
            coEvery { factory.create(any(), any()) } answers {
                val config = firstArg<AIProviderConfig>()
                reusable.getOrPut(config.id to config.effectiveModel) {
                    AnthropicAdapter(api).apply {
                        this.providerId = config.id
                        this.model = config.effectiveModel
                        baseUrl = apiBaseUrl
                        apiKey = "synthetic-key"
                        maxOutputTokens = metadata.getValue(config.id to config.effectiveModel).outputTokens
                        maxNetworkRetries = retries
                        firstByteTimeoutMs = 3_000
                    }.also { adapters += it }
                }
            }
            coEvery {
                compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                compactionOutputLimits += arg<AnthropicAdapter>(4).maxOutputTokens
                compactionInputs += arg<Int>(7)
                beforeCompaction()
                compact(firstArg())
            }
            coEvery { records.insert(any()) } answers { statistics += firstArg<LlmCallRecordEntity>() }
        }

        fun addModel(id: String, value: ModelMetadata) {
            metadata[id to value.id] = value
            val previous = configurations[id]
            configurations[id] = previous?.copy(models = (previous.models + value.id).distinct())
                ?: AIProviderConfig(
                    id = id, name = id, type = ProviderType.ANTHROPIC, apiKey = "synthetic-key",
                    baseUrl = "https://example.invalid", defaultModel = value.id, models = listOf(value.id)
                )
        }

        fun longContext(inputTokens: Int, effort: String? = "high"): AgentContext = context.copy(
            reasoningEffort = effort,
            history = listOf(
                AgentMessage.UserMessage(content = "earlier request"),
                AgentMessage.AssistantMessage(content = "earlier reply", inputTokens = inputTokens)
            ),
            lastInputTokens = inputTokens
        )

        suspend fun collect(
            requestContext: AgentContext = context,
            onEvent: suspend (AgentEvent) -> Unit = {}
        ): List<AgentEvent> {
            val events = mutableListOf<AgentEvent>()
            workflow.executeEvents("test", requestContext, emptyList<AgentTool>()).collect { event ->
                events += event
                onEvent(event)
                if (event is AgentEvent.AssistantText) event.persisted?.complete(Unit)
            }
            return events
        }
    }

    private fun assertCompleted(events: List<AgentEvent>) {
        assertTrue(events.filterIsInstance<AgentEvent.Failed>().toString(), events.none { it is AgentEvent.Failed })
        assertEquals(1, events.count { it is AgentEvent.Completed })
        assertEquals("done", events.filterIsInstance<AgentEvent.AssistantText>().last().content)
    }

    private fun assertClip(body: JsonObject, events: List<AgentEvent>, window: Int, inputBudget: Int) {
        val usage = events.filterIsInstance<AgentEvent.ContextUsage>().first()
        assertEquals(inputBudget, usage.inputBudget)
        assertTrue(usage.estimated)
        assertTrue(usage.inputTokens < usage.inputBudget)
        assertEquals(window - usage.inputTokens, body["max_tokens"].asInt)
    }

    @Test(timeout = 15_000)
    fun shortAdaptiveContextKeeps128kForHighDisabledAndDefaultThinking() = runBlocking {
        for (effort in listOf("high", "none", "default", null)) {
            KeyRoutingWireFixture(reply()).use { wire ->
                val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl)
                val events = fixture.collect(fixture.context.copy(reasoningEffort = effort))
                assertCompleted(events)
                val body = wire.requests().single().body
                assertEquals(128_000, body["max_tokens"].asInt)
                when (effort) {
                    "high" -> {
                        assertEquals("adaptive", body.getAsJsonObject("thinking")["type"].asString)
                        assertEquals("high", body.getAsJsonObject("output_config")["effort"].asString)
                    }
                    "none" -> assertEquals("between_tools", body.getAsJsonObject("thinking")["type"].asString)
                    else -> {
                        assertFalse(body.has("thinking"))
                        assertFalse(body.has("output_config"))
                    }
                }
                assertEquals(listOf(128_000), fixture.compactionOutputLimits)
                assertEquals(128_000, fixture.adapters.single().maxOutputTokens)
                assertEquals(991_808, events.filterIsInstance<AgentEvent.ContextUsage>().first().inputBudget)
            }
        }
    }

    @Test(timeout = 15_000)
    fun shortTraditionalContextKeeps64kWithoutLoweringSelectedThinkingBudget() = runBlocking {
        for ((effort, budget) in listOf("high" to 8_192, "medium" to 4_096, "low" to 1_024, "none" to null, "default" to null)) {
            KeyRoutingWireFixture(reply()).use { wire ->
                val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, TRADITIONAL)
                assertCompleted(fixture.collect(fixture.context.copy(reasoningEffort = effort)))
                val body = wire.requests().single().body
                assertEquals(64_000, body["max_tokens"].asInt)
                when (effort) {
                    "none" -> assertEquals("disabled", body.getAsJsonObject("thinking")["type"].asString)
                    "default" -> assertFalse(body.has("thinking"))
                    else -> {
                        assertEquals("enabled", body.getAsJsonObject("thinking")["type"].asString)
                        assertEquals(budget, body.getAsJsonObject("thinking")["budget_tokens"].asInt)
                    }
                }
                assertEquals(64_000, fixture.adapters.single().maxOutputTokens)
            }
        }
    }

    @Test(timeout = 15_000)
    fun longAdaptiveContextClipsFinalWireAndRestoresForTheNextShortRequest() = runBlocking {
        KeyRoutingWireFixture(reply(), reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl)
            val longEvents = fixture.collect(fixture.longContext(970_000))
            assertCompleted(longEvents)
            assertEquals(128_000, fixture.adapters.single().maxOutputTokens)
            assertCompleted(fixture.collect(fixture.context.copy(reasoningEffort = "high")))
            val requests = wire.requests()
            assertClip(requests[0].body, longEvents, 1_000_000, 991_808)
            assertTrue(requests[0].body["max_tokens"].asInt < 128_000)
            assertEquals(128_000, requests[1].body["max_tokens"].asInt)
            assertEquals(listOf(128_000, 128_000), fixture.compactionOutputLimits)
        }
    }

    @Test(timeout = 15_000)
    fun longTraditionalContextClipsWireAndKeepsHighThinkingWhenItFits() = runBlocking {
        for ((effort, input) in listOf("high" to 180_000, "low" to 190_000, "none" to 190_000, "default" to 190_000)) {
            KeyRoutingWireFixture(reply()).use { wire ->
                val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, TRADITIONAL)
                val events = fixture.collect(fixture.longContext(input, effort))
                assertCompleted(events)
                val body = wire.requests().single().body
                assertClip(body, events, 200_000, 191_808)
                when (effort) {
                    "high", "low" -> {
                        val budget = if (effort == "high") 8_192 else 1_024
                        assertEquals(budget, body.getAsJsonObject("thinking")["budget_tokens"].asInt)
                        assertTrue(body["max_tokens"].asInt >= budget + 4_096)
                    }
                    "none" -> assertEquals("disabled", body.getAsJsonObject("thinking")["type"].asString)
                    else -> assertFalse(body.has("thinking"))
                }
                assertEquals(64_000, fixture.adapters.single().maxOutputTokens)
            }
        }
    }

    @Test(timeout = 15_000)
    fun insufficientTraditionalThinkingBudgetFailsAfterPreparationWithoutAnyHttpRequest() = runBlocking {
        KeyRoutingWireFixture(reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, TRADITIONAL)
            val events = fixture.collect(fixture.longContext(190_000))
            val failure = events.filterIsInstance<AgentEvent.Failed>().single()
            assertEquals("output_budget_insufficient", failure.reasonCode)
            assertEquals(BUDGET_ERROR, failure.error)
            assertEquals(1, events.count { it is AgentEvent.Completed })
            val usage = events.filterIsInstance<AgentEvent.ContextUsage>().single()
            assertEquals(191_808, usage.inputBudget)
            assertTrue(usage.inputTokens < 191_808)
            assertTrue(200_000 - usage.inputTokens < 12_288)
            assertTrue(wire.requests().isEmpty())
            assertEquals(listOf(64_000), fixture.compactionOutputLimits)
            assertEquals(64_000, fixture.adapters.single().maxOutputTokens)
            assertEquals("error", fixture.statistics.single().status)
            assertEquals(0, fixture.statistics.single().retryCount)
            assertTrue(events.none { it is AgentEvent.AssistantText })
        }
    }

    @Test(timeout = 15_000)
    fun successfulCompactionUsesThePreparedInputInsteadOfTheOldHighBaseline() = runBlocking {
        KeyRoutingWireFixture(reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, TRADITIONAL)
            fixture.compact = { CompactionResult(listOf(AgentMessage.UserMessage(content = "summary")), compacted = true) }
            val events = fixture.collect(fixture.longContext(190_000))
            assertCompleted(events)
            assertTrue(fixture.compactionInputs.single() >= 190_000)
            assertTrue(events.filterIsInstance<AgentEvent.ContextUsage>().first().inputTokens < 1_000)
            assertEquals(64_000, wire.requests().single().body["max_tokens"].asInt)
            assertEquals(64_000, fixture.adapters.single().maxOutputTokens)
        }
    }

    @Test(timeout = 15_000)
    fun inputBudgetFailureStillStopsBeforeStreamingAndDoesNotChangeOutputSettings() = runBlocking {
        KeyRoutingWireFixture(reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl)
            val events = fixture.collect(fixture.longContext(995_000))
            assertEquals("input_budget_exceeded", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
            assertTrue(wire.requests().isEmpty())
            assertEquals(128_000, fixture.adapters.single().maxOutputTokens)
            assertTrue(fixture.statistics.isEmpty())
        }
    }

    @Test(timeout = 15_000)
    fun invalidOutputAndContextMetadataUseSafeFallbackAndRestoreOriginalValues() = runBlocking {
        for ((window, output) in listOf(0 to null, -1 to -1, 200_000 to 0)) {
            KeyRoutingWireFixture(reply()).use { wire ->
                val unknown = ModelMetadata(id = "custom-unknown-model", contextTokens = window, outputTokens = output)
                val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, unknown)
                val events = fixture.collect()
                assertCompleted(events)
                assertEquals(8_192, wire.requests().single().body["max_tokens"].asInt)
                assertEquals(output, fixture.adapters.single().maxOutputTokens)
                assertEquals(if (window > 0) 191_808 else 119_808,
                    events.filterIsInstance<AgentEvent.ContextUsage>().first().inputBudget)
                assertFalse(wire.requests().single().body.has("thinking"))
            }
        }
    }

    @Test(timeout = 15_000)
    fun missingTraditionalOutputMetadataDoesNotExpandFallbackToFitHighThinking() = runBlocking {
        for (output in listOf(null, 0, -1)) {
            KeyRoutingWireFixture(reply()).use { wire ->
                val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, TRADITIONAL.copy(outputTokens = output))
                val events = fixture.collect(fixture.context.copy(reasoningEffort = "high"))
                assertEquals("output_budget_insufficient", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
                assertEquals(BUDGET_ERROR, events.filterIsInstance<AgentEvent.Failed>().single().error)
                assertTrue(wire.requests().isEmpty())
                assertEquals(output, fixture.adapters.single().maxOutputTokens)
                assertEquals("error", fixture.statistics.single().status)
            }
        }
    }

    @Test(timeout = 15_000)
    fun invalidContextWindowStillClipsAValidModelOutputLimit() = runBlocking {
        KeyRoutingWireFixture(reply()).use { wire ->
            val unknownWindow = TRADITIONAL.copy(contextTokens = 0)
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, unknownWindow)
            val events = fixture.collect(fixture.longContext(100_000, "none"))
            assertCompleted(events)
            assertClip(wire.requests().single().body, events, 128_000, 119_808)
            assertEquals(64_000, fixture.adapters.single().maxOutputTokens)
        }
    }

    @Test(timeout = 15_000)
    fun httpFailureRestoresModelLimitBeforeASecondCollection() = runBlocking {
        KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"invalid request\"}}", 400), reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl)
            val failureEvents = fixture.collect(fixture.longContext(970_000))
            assertEquals(1, failureEvents.filterIsInstance<AgentEvent.Failed>().size)
            assertEquals("error", fixture.statistics.single().status)
            assertEquals(128_000, fixture.adapters.single().maxOutputTokens)
            assertCompleted(fixture.collect())
            val requests = wire.requests()
            assertClip(requests[0].body, failureEvents, 1_000_000, 991_808)
            assertEquals(128_000, requests[1].body["max_tokens"].asInt)
        }
    }

    @Test(timeout = 15_000)
    fun staircaseRetryKeepsTheSameClipAndRestoresBeforeTheNextCall() = runBlocking {
        KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"busy\"}}", 503), reply(), reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl)
            fixture.retries = 1
            val events = fixture.collect(fixture.longContext(970_000))
            assertCompleted(events)
            assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().size)
            assertEquals(1, fixture.statistics.single().retryCount)
            assertEquals(128_000, fixture.adapters.single().maxOutputTokens)
            assertCompleted(fixture.collect())
            val requests = wire.requests()
            assertEquals(3, requests.size)
            assertClip(requests[0].body, events, 1_000_000, 991_808)
            assertEquals(requests[0].body["max_tokens"], requests[1].body["max_tokens"])
            assertEquals(128_000, requests[2].body["max_tokens"].asInt)
        }
    }

    @Test(timeout = 15_000)
    fun cancellationAfterHttpAdmissionRestoresBeforeTheNextCall() = runBlocking {
        withTimeout(10_000) {
            KeyRoutingWireFixture(reply(), reply()).use { wire ->
                val realApi = wire.api(AnthropicApi::class.java)
                val admitted = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                val held = AtomicReference<Response<ResponseBody>?>()
                var holdResponse = true
                val api = object : AnthropicApi by realApi {
                    override fun streamMessage(
                        url: String, apiKey: String, version: String, extraHeaders: Map<String, String>,
                        request: com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
                    ): Call<ResponseBody> {
                        val call = realApi.streamMessage(url, apiKey, version, extraHeaders, request)
                        if (!holdResponse) return call
                        return object : Call<ResponseBody> by call {
                            override fun enqueue(callback: Callback<ResponseBody>) {
                                call.enqueue(object : Callback<ResponseBody> {
                                    override fun onResponse(call: Call<ResponseBody>, response: Response<ResponseBody>) {
                                        held.set(response)
                                        admitted.complete(Unit)
                                    }
                                    override fun onFailure(call: Call<ResponseBody>, t: Throwable) {
                                        callback.onFailure(call, t)
                                    }
                                })
                            }
                            override fun cancel() {
                                held.getAndSet(null)?.body()?.close()
                                call.cancel()
                                cancelled.complete(Unit)
                            }
                        }
                    }
                }
                val fixture = Fixture(api, wire.baseUrl)
                val job = launch { fixture.collect(fixture.longContext(970_000)) }
                admitted.await()
                assertTrue(fixture.adapters.single().maxOutputTokens!! < 128_000)
                job.cancelAndJoin()
                cancelled.await()
                assertEquals(128_000, fixture.adapters.single().maxOutputTokens)
                assertEquals("cancelled", fixture.statistics.single().status)
                holdResponse = false
                assertCompleted(fixture.collect())
                assertEquals(2, wire.requests().size)
                assertTrue(wire.requests()[0].body["max_tokens"].asInt < 128_000)
                assertEquals(128_000, wire.requests()[1].body["max_tokens"].asInt)
            }
        }
    }

    @Test(timeout = 15_000)
    fun selectionChangedDuringPreparationKeepsOldSnapshotAndRestoresBothModels() = runBlocking {
        for (nextProvider in listOf("provider", "other-provider")) {
            KeyRoutingWireFixture(reply("max_tokens"), reply()).use { wire ->
                val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl)
                fixture.addModel(nextProvider, TRADITIONAL)
                fixture.beforeCompaction = {
                    fixture.providerId = nextProvider
                    fixture.model = TRADITIONAL.id
                }
                val events = fixture.collect(fixture.longContext(970_000)) { event ->
                    if (event is AgentEvent.AssistantText) assertEquals(128_000, fixture.adapters.first().maxOutputTokens)
                }
                assertCompleted(events)
                val requests = wire.requests()
                assertEquals(listOf(ADAPTIVE.id, TRADITIONAL.id), requests.map { it.body["model"].asString })
                assertClip(requests[0].body, events, 1_000_000, 991_808)
                assertEquals(64_000, requests[1].body["max_tokens"].asInt)
                assertEquals(listOf(128_000, 64_000), fixture.adapters.map { it.maxOutputTokens })
                assertEquals(listOf(128_000, 64_000), fixture.compactionOutputLimits)
                assertEquals(listOf("provider", nextProvider), fixture.statistics.map { it.providerId })
                assertEquals(listOf(991_808, 991_808, 191_808, 191_808),
                    events.filterIsInstance<AgentEvent.ContextUsage>().map { it.inputBudget })
            }
        }
    }

    @Test(timeout = 15_000)
    fun recoveryRetryKeepsItsStepRevisionAndRestoresTheClippedProvider() = runBlocking {
        KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"busy\"}}", 503), reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl)
            fixture.retries = 1
            val first = RecoveryStep(1, 1L)
            val restarted = RecoveryStep(1, 2L)
            coEvery { fixture.recovery.beginStep("run") } returns first
            coEvery { fixture.recovery.restartStream("run", first) } returns restarted
            coEvery { fixture.recovery.isCurrent("run") } returns true
            coEvery { fixture.recovery.saveDraft(any(), any(), any(), any()) } returns true
            val events = fixture.collect(fixture.longContext(970_000).copy(recoveryRunId = "run"))
            assertCompleted(events)
            assertEquals(restarted, events.filterIsInstance<AgentEvent.AssistantText>().single().recoveryStep)
            coVerify(exactly = 1) { fixture.recovery.beginStep("run") }
            coVerify(exactly = 1) { fixture.recovery.restartStream("run", first) }
            assertEquals(128_000, fixture.adapters.single().maxOutputTokens)
            val requests = wire.requests()
            assertEquals(2, requests.size)
            assertClip(requests[0].body, events, 1_000_000, 991_808)
            assertEquals(requests[0].body["max_tokens"], requests[1].body["max_tokens"])
            assertNull(events.filterIsInstance<AgentEvent.Failed>().firstOrNull())
        }
    }

    @Test(timeout = 15_000)
    fun recoveryBudgetFailureDoesNotRestartStepOrWriteDraftAndSettlesZeroTokens() = runBlocking {
        KeyRoutingWireFixture(reply()).use { wire ->
            val fixture = Fixture(wire.api(AnthropicApi::class.java), wire.baseUrl, TRADITIONAL)
            coEvery { fixture.recovery.beginStep("run") } returns RecoveryStep(3, 7L)

            val events = fixture.collect(fixture.longContext(190_000).copy(recoveryRunId = "run"))

            val failure = events.filterIsInstance<AgentEvent.Failed>().single()
            assertEquals("output_budget_insufficient", failure.reasonCode)
            assertEquals(BUDGET_ERROR, failure.error)
            assertEquals(1, events.count { it is AgentEvent.Completed })
            assertTrue(events.none { it is AgentEvent.AssistantText || it is AgentEvent.Retrying })
            val usage = events.filterIsInstance<AgentEvent.ContextUsage>().single()
            assertEquals(191_808, usage.inputBudget)
            assertTrue(usage.inputTokens < usage.inputBudget)
            assertTrue(200_000 - usage.inputTokens < 12_288)
            assertEquals(listOf(64_000), fixture.compactionOutputLimits)
            assertEquals(64_000, fixture.adapters.single().maxOutputTokens)
            assertTrue(wire.requests().isEmpty())
            coVerify(exactly = 1) { fixture.recovery.beginStep(any()) }
            coVerify(exactly = 1) { fixture.recovery.beginStep("run") }
            coVerify(exactly = 0) { fixture.recovery.restartStream(any(), any()) }
            coVerify(exactly = 0) { fixture.recovery.saveDraft(any(), any(), any(), any()) }
            val record = fixture.statistics.single()
            assertEquals("session", record.sessionId)
            assertEquals("provider", record.providerId)
            assertEquals(TRADITIONAL.id, record.model)
            assertEquals("chat", record.kind)
            assertEquals("error", record.status)
            assertTrue(!record.errorMessage.isNullOrBlank())
            assertEquals(0, record.inputTokens)
            assertEquals(0, record.outputTokens)
            assertEquals(0, record.cachedInputTokens)
            assertEquals(0, record.cacheCreationTokens)
            assertEquals(0, record.retryCount)
            assertNull(record.stopReason)
        }
    }
}
