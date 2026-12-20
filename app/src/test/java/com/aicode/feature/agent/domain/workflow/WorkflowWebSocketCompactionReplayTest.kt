package com.aicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.OpenAIAdapter
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.domain.provider.ResponsesWebSocketOutcomeUnknownException
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class WorkflowWebSocketCompactionReplayTest {
    @Before
    fun prepare() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        mockkObject(FileLogger)
        every { FileLogger.memoryCheckpoint(any(), any(), any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        mockkConstructor(OpenAIAdapter::class)
    }

    @After
    fun cleanup() {
        unmockkConstructor(OpenAIAdapter::class)
        unmockkObject(FileLogger)
        unmockkStatic(SystemClock::class)
    }

    @Test
    fun unknownAutomaticCompactionOutcomeCannotBeReplayedByMainRequestContextOverflow() = runBlocking {
        withTimeout(10_000) {
            val config = AIProviderConfig(id = "provider", name = "Synthetic provider", type = ProviderType.OPENAI,
                apiKey = "test-key", baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model"))
            val providers = mockk<AIProviderRepository>()
            coEvery { providers.getProviderById(config.id) } returns config
            val defaults = mockk<DefaultModelSettingsRepository>()
            coEvery { defaults.getDefaultProviderId() } returns config.id
            coEvery { defaults.getDefaultModel() } returns config.effectiveModel
            val compactionSettings = mockk<CompactionModelSettingsRepository>()
            coEvery { compactionSettings.getCompactionProviderId() } returns ""
            val metadata = mockk<ModelMetadataService>()
            coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata("model", contextTokens = 100_000)
            val prompts = mockk<SystemPromptProvider>()
            every { prompts.build(any()) } returns "system"
            val compactor = mockk<ContextCompactor>()
            val forced = mutableListOf<Boolean>()
            coEvery { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                forced += arg<Boolean>(3)
                arg<suspend (AgentEvent) -> Unit>(8).invoke(AgentEvent.CompactionFailed("compaction_ws_outcome_unknown", "attempt"))
                CompactionResult(firstArg<List<AgentMessage>>(), false)
            }
            var mainRequests = 0
            every { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) } answers {
                mainRequests++
                flow { throw StreamApiException("context_length_exceeded", "context_length_exceeded") }
            }
            val workflow = workflow(providers, metadata, prompts, compactor, compactionSettings, defaults)
            val events = workflow.executeEvents("continue", AgentContext(null, null, "/project", null), emptyList()).toList()

            assertEquals(listOf(false), forced)
            assertEquals(1, mainRequests)
            assertEquals(listOf("compaction_ws_outcome_unknown"), events.filterIsInstance<AgentEvent.CompactionFailed>().map { it.reason })
            assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
            assertTrue(events.none { it is AgentEvent.AssistantText })
            assertTrue(events.last() is AgentEvent.Completed)
            coVerify(exactly = 1) { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        }
    }

    @Test
    fun sameModelConfigurationRefreshCannotReplayUnknownCompactionDuringContinuation() = runBlocking {
        withTimeout(10_000) {
            val original = AIProviderConfig(id = "provider", name = "Synthetic provider", type = ProviderType.OPENAI,
                apiKey = "test-key", baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model"))
            val edited = original.copy(name = "Edited provider", customHeaders = mapOf("X-Synthetic" to "changed"))
            var selected = original
            val providers = mockk<AIProviderRepository>()
            coEvery { providers.getProviderById(original.id) } coAnswers { selected }
            val defaults = mockk<DefaultModelSettingsRepository>()
            coEvery { defaults.getDefaultProviderId() } returns original.id
            coEvery { defaults.getDefaultModel() } returns original.effectiveModel
            val compactionSettings = mockk<CompactionModelSettingsRepository>()
            coEvery { compactionSettings.getCompactionProviderId() } returns ""
            val metadata = mockk<ModelMetadataService>()
            coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata("model", contextTokens = 100_000)
            val prompts = mockk<SystemPromptProvider>()
            every { prompts.build(any()) } returns "system"
            val compactor = mockk<ContextCompactor>()
            coEvery { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                arg<suspend (AgentEvent) -> Unit>(8).invoke(AgentEvent.CompactionFailed("compaction_ws_outcome_unknown", "attempt"))
                CompactionResult(firstArg<List<AgentMessage>>(), false)
            }
            var mainRequests = 0
            every { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) } answers {
                val request = ++mainRequests
                flow {
                    if (request == 1) selected = edited
                    emit(AIStreamChunk.Final(AIResponse("", stopReason = if (request == 1) "length" else "stop")))
                }
            }
            val workflow = workflow(providers, metadata, prompts, compactor, compactionSettings, defaults)
            val events = workflow.executeEvents("continue", AgentContext(null, null, "/project", null), emptyList()).toList()

            assertEquals(2, mainRequests)
            assertEquals(listOf("compaction_ws_outcome_unknown"), events.filterIsInstance<AgentEvent.CompactionFailed>().map { it.reason })
            assertTrue(events.none { it is AgentEvent.Failed || it is AgentEvent.AssistantText })
            assertTrue(events.last() is AgentEvent.Completed)
            coVerify(exactly = 1) { compactor.compactIfNeeded(any(), any(), any(), false, any(), any(), any(), any(), any()) }
            coVerify(exactly = 0) { compactor.compactIfNeeded(any(), any(), any(), true, any(), any(), any(), any(), any()) }
            verify(exactly = 1) { anyConstructed<OpenAIAdapter>().customHeaders = edited.customHeaders }
        }
    }

    @Test
    fun wrappedUnknownStreamOutcomeUsesSafeLocalizedFailureWithoutExposingCause() = runBlocking {
        withTimeout(10_000) {
            val config = AIProviderConfig(id = "provider", name = "Synthetic provider", type = ProviderType.OPENAI,
                apiKey = "test-key", baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model"))
            val providers = mockk<AIProviderRepository>()
            coEvery { providers.getProviderById(config.id) } returns config
            val defaults = mockk<DefaultModelSettingsRepository>()
            coEvery { defaults.getDefaultProviderId() } returns config.id
            coEvery { defaults.getDefaultModel() } returns config.effectiveModel
            val compactionSettings = mockk<CompactionModelSettingsRepository>()
            coEvery { compactionSettings.getCompactionProviderId() } returns ""
            val metadata = mockk<ModelMetadataService>()
            coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata("model", contextTokens = 100_000)
            val prompts = mockk<SystemPromptProvider>()
            every { prompts.build(any()) } returns "system"
            val compactor = mockk<ContextCompactor>()
            coEvery { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                CompactionResult(firstArg<List<AgentMessage>>(), false)
            }
            every { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) } returns flow {
                throw IOException("responses_websocket_outcome_unknown private-ws-marker",
                    ResponsesWebSocketOutcomeUnknownException(IOException("private-ws-marker")))
            }
            val workflow = workflow(providers, metadata, prompts, compactor, compactionSettings, defaults)
            val events = workflow.executeEvents("continue", AgentContext(null, null, "/project", null), emptyList()).toList()

            val failure = events.filterIsInstance<AgentEvent.Failed>().single()
            assertEquals("Unconfirmed result; automatic replay stopped", failure.error)
            assertFalse(failure.error.contains("responses_websocket_outcome_unknown"))
            assertFalse(failure.error.contains("private-ws-marker"))
            assertTrue(events.none { it is AgentEvent.CompactionFailed || it is AgentEvent.AssistantText })
            assertTrue(events.last() is AgentEvent.Completed)
            verify(exactly = 1) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
        }
    }

    private fun workflow(
        providers: AIProviderRepository,
        metadata: ModelMetadataService,
        prompts: SystemPromptProvider,
        compactor: ContextCompactor,
        compactionSettings: CompactionModelSettingsRepository,
        defaults: DefaultModelSettingsRepository
    ): StatefulAgentWorkflow {
        val factory = ProviderInstanceFactory(mockk(), mockk(), mockk(), metadata, mockk(relaxed = true),
            ProviderKeyRotator(), ProviderRequestConcurrencyLimiter(),
            webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
            httpHooks = javax.inject.Provider { mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true) })
        return StatefulAgentWorkflow(
            toolRegistry = mockk(), aiProviderRepository = providers, providerFactory = factory,
            promptProvider = prompts, permissionManager = mockk(), policyEngine = mockk(), contextCompactor = compactor,
            toolOutputStore = mockk(), modelMetadataService = metadata, compactionModelSettingsRepository = compactionSettings,
            titleModelSettingsRepository = mockk(), defaultModelSettingsRepository = defaults,
            generalSettingsRepository = mockk(relaxed = true), sessionUseCase = mockk(),
            messagePersistenceUseCase = mockk(), checkpointManager = mockk(), llmCallRecordDao = mockk(relaxed = true),
            agentNotificationCenter = mockk(), eventInjector = mockk(), fileAccess = mockk(),
            appContext = mockk {
                every { getString(R.string.agent_llm_call_failed, any<String>()) } answers {
                    "LLM call failed: ${secondArg<Array<*>>().single()}"
                }
                every { getString(any()) } answers {
                    if (firstArg<Int>() == R.string.provider_response_websocket_outcome_unknown) {
                        "Unconfirmed result; automatic replay stopped"
                    } else "Deferred until plan approval"
                }
            },
            rootCommandManager = mockk(), shizukuManager = mockk(), recoveryRepository = mockk(),
            workspaceExecutionContextFactory = mockk(), pluginHooks = mockk(relaxed = true)
        )
    }
}
