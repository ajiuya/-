package com.aicode.feature.settings.presentation

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.aicode.core.util.FileLogger
import com.aicode.core.util.LogLevel
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerImageCatalogData
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.data.local.dao.CallSummary
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.dao.RecentCallRecord
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aicode.feature.agent.domain.skill.SkillRepository
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.agent.domain.subagent.SubagentTierSelection
import com.aicode.feature.settings.data.remote.FetchModelsResult
import com.aicode.feature.settings.data.remote.ModelApiService
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.remote.ModelTestResult
import com.aicode.feature.settings.data.repository.AppThemeMode
import com.aicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.aicode.feature.settings.data.repository.ChatBubbleStyle
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProxyConfig
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.settings.data.repository.ThemeSettingsRepository
import com.aicode.feature.settings.data.repository.UpdateChannel
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.modelMetadataKey
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.terminal.data.repository.TerminalSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsProviderRoutingTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val requests = mutableListOf<Request>()
    private val api = mockk<ModelApiService>()
    private val limiter = ProviderRequestConcurrencyLimiter()
    private val callsCount = MutableStateFlow(0)
    private val dao = mockk<LlmCallRecordDao>(relaxed = true) {
        every { getTrendStats(any(), any(), any(), any(), any(), any()) } returns MutableStateFlow(emptyList())
        every { getSummary(any(), any(), any()) } returns MutableStateFlow(CallSummary(0, 0, 0, 0, 0, 0, null, null))
        every { getProviderStats(any(), any(), any()) } returns MutableStateFlow(emptyList())
        every { getModelStats(any(), any(), any()) } returns MutableStateFlow(emptyList())
        every { getModelProviderCostStats(any(), any(), any()) } returns MutableStateFlow(emptyList())
        every { getCallsCount(any(), any(), any(), any(), any()) } returns callsCount
        every { getRecentCalls(any(), any(), any(), any(), any(), any(), any()) } answers {
            val limit = secondArg<Int>()
            val offset = thirdArg<Int>()
            val provider = arg<String?>(3)
            val model = arg<String?>(4)
            val kind = arg<String?>(5)
            val status = arg<String?>(6)
            callsCount.map { total ->
                (offset until minOf(offset + limit, total)).map { index ->
                    RecentCallRecord(LlmCallRecordEntity(
                        id = index.toLong() + 1, createdAt = 1,
                        providerId = provider, model = model, kind = kind ?: "chat", status = status ?: "success"
                    ), null)
                }
            }
        }
    }
    private val metadata = mockk<ModelMetadataService>()
    private val providerFlow = MutableStateFlow<List<AIProviderConfig>>(emptyList())
    private val providers = mockk<AIProviderRepository>(relaxed = true) {
        every { getAllProviders() } returns providerFlow
    }
    private val testResult = ModelTestResult(true, 1, "Synthetic result")
    private val modelMetadata = ModelMetadata(id = "fake-new-model", contextTokens = 4096)
    private val config = AIProviderConfig(
        id = "settings-fixture", name = "Synthetic provider", type = ProviderType.ANTHROPIC,
        apiKey = "fake-single", baseUrl = "https://default.example.test/base", defaultModel = "fake-model",
        multiKeyEnabled = true, useFullUrl = true, useResponseApi = true,
        apiKeys = listOf(
            ProviderKey("", baseUrl = "https://blank.example.test/"),
            ProviderKey("fake-first", baseUrl = "https://first.example.test/custom"),
            ProviderKey("fake-second", baseUrl = "https://second.example.test/custom")
        ),
        customHeaders = mapOf("X-Fake-Route" to "unchanged-fixture-header")
    )
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun prepare() {
        Dispatchers.setMain(dispatcher)
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } returns Unit
        coEvery { api.fetchModels(any(), any(), any(), any(), any()) } answers {
            requests += Request(firstArg(), secondArg(), thirdArg(), arg(3), null, null, arg(4))
            Result.success(FetchModelsResult(listOf("fake-new-model"), testResult))
        }
        coEvery { api.testModel(any(), any(), any(), any(), any(), any(), any()) } answers {
            requests += Request(firstArg(), secondArg(), thirdArg(), arg(3), arg(4), arg(5), arg(6))
            testResult
        }
        coEvery { metadata.resolveAll(any(), any(), any()) } returns mapOf("fake-new-model" to modelMetadata)
        viewModel = createViewModel()
        store.put("settings-routing", viewModel)
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun release() {
        try {
            store.clear()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(FileLogger)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun fetchUsesFirstUsableKeyAndItsAddressWithOriginalFlagsAndHeaders() = runTest(dispatcher) {
        viewModel.fetchModels(config)
        runCurrent()
        assertRequest("https://first.example.test/custom", "fake-first")
        assertEquals(FetchState.Success(listOf("fake-new-model"), testResult), viewModel.fetchState.value)
    }

    @Test
    fun fetchWithEmptyOverrideUsesDefaultAddress() = runTest(dispatcher) {
        viewModel.fetchModels(config.copy(apiKeys = listOf(ProviderKey("fake-first", baseUrl = "  "))))
        runCurrent()
        assertRequest("https://default.example.test/base", "fake-first")
    }

    @Test
    fun disabledMultiKeyFetchUsesSingleKeyAndDefaultAddress() = runTest(dispatcher) {
        viewModel.fetchModels(config.copy(multiKeyEnabled = false))
        runCurrent()
        assertRequest("https://default.example.test/base", "fake-single")
    }

    @Test
    fun testModelUsesTheSameKeyAddressPairAndPreservesRequestedModel() = runTest(dispatcher) {
        viewModel.testModel(config, "fake-tested-model")
        runCurrent()
        assertRequest("https://first.example.test/custom", "fake-first", "fake-tested-model")
        assertEquals(testResult, viewModel.testResults.value["fake-tested-model"])
        assertTrue(viewModel.testing.value.isEmpty())
    }

    @Test
    fun runModelTestUsesFirstKeyAddressPairWithoutPublishingListState() = runTest(dispatcher) {
        assertEquals(testResult, viewModel.runModelTest(config, "fake-tested-model"))
        assertRequest("https://first.example.test/custom", "fake-first", "fake-tested-model")
        assertTrue(viewModel.testResults.value.isEmpty())
        assertTrue(viewModel.testing.value.isEmpty())
    }

    @Test
    fun editedRepositoryDoesNotReplaceCallerSnapshotDuringQueuedFetch() = runTest(dispatcher) {
        viewModel.fetchModels(config)
        providerFlow.value = listOf(config.copy(
            type = ProviderType.GEMINI, baseUrl = "https://later.example.test/", apiKey = "fake-later",
            multiKeyEnabled = false, models = listOf("unrelated-model")
        ))
        runCurrent()
        assertRequest("https://first.example.test/custom", "fake-first")
        assertEquals(modelMetadata, viewModel.modelMetadata.value[modelMetadataKey(config.id, "fake-new-model")])
        coVerify(exactly = 1) { metadata.resolveAll(config.id, config.type, listOf("fake-new-model")) }
        coVerify(exactly = 0) { providers.getProviderById(any()) }
        coVerify(exactly = 0) { providers.saveProvider(any()) }
    }

    @Test
    fun queuedTestKeepsCallerTypeFlagsHeadersAndAddressAfterRepositoryChanges() = runTest(dispatcher) {
        viewModel.testModel(config, "fake-tested-model")
        providerFlow.value = listOf(config.copy(multiKeyEnabled = false, customHeaders = emptyMap()))
        runCurrent()
        assertRequest("https://first.example.test/custom", "fake-first", "fake-tested-model")
        coVerify(exactly = 0) { providers.getProviderById(any()) }
    }

    @Test
    fun invalidOverrideFailsBothConnectivityEntrypointsWithoutSending() = runTest(dispatcher) {
        val snapshot = config.copy(apiKeys = listOf(ProviderKey("fake-first", baseUrl = "ftp://invalid.example.test/")))
        viewModel.testModel(snapshot, "fake-tested-model")
        runCurrent()
        val expected = ModelTestResult(false, 0, "Invalid provider key base URL")
        assertEquals(expected, viewModel.testResults.value["fake-tested-model"])
        assertTrue(viewModel.testing.value.isEmpty())
        assertEquals(expected, viewModel.runModelTest(snapshot, "fake-tested-model"))
        assertTrue(requests.isEmpty())
        coVerify(exactly = 0) { api.testModel(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun invalidOverrideFailsFetchWithoutCallingApiOrResolvingMetadata() = runTest(dispatcher) {
        val snapshot = config.copy(apiKeys = listOf(ProviderKey("fake-first", baseUrl = "https://invalid.example.test/with space")))
        viewModel.fetchModels(snapshot)
        runCurrent()
        assertEquals(FetchState.Error("Invalid provider key base URL"), viewModel.fetchState.value)
        assertTrue(requests.isEmpty())
        coVerify(exactly = 0) { api.fetchModels(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { metadata.resolveAll(any(), any(), any()) }
    }

    @Test
    fun runModelTestDoesNotConvertCancellationOrUnexpectedServiceFailureToConfigErrors() = runTest(dispatcher) {
        val cancellation = CancellationException("Synthetic cancellation")
        coEvery { api.testModel(any(), any(), any(), any(), any(), any(), any()) } throws cancellation
        assertSame(cancellation, runCatching { viewModel.runModelTest(config, "fake-model") }.exceptionOrNull())
        val unexpected = IllegalStateException("Synthetic service failure")
        coEvery { api.testModel(any(), any(), any(), any(), any(), any(), any()) } throws unexpected
        assertSame(unexpected, runCatching { viewModel.runModelTest(config, "fake-model") }.exceptionOrNull())
    }

    @Test
    fun fetchAndConnectivityShareTheInjectedProviderPermitExactlyOnce() = runTest(dispatcher) {
        val limited = config.copy(maxConcurrentRequests = 1)
        val release = CompletableDeferred<Unit>()
        val holder = launch { limiter.withPermit(limited.id, 1) { release.await() } }
        runCurrent()
        viewModel.fetchModels(limited)
        val test = async { viewModel.runModelTest(limited, "queued-model") }
        runCurrent()
        assertTrue(requests.isEmpty())
        release.complete(Unit)
        holder.join()
        runCurrent()
        assertEquals(testResult, test.await())
        assertEquals(2, requests.size)
        assertEquals(listOf(null, "queued-model"), requests.map { it.model })
        assertEquals(FetchState.Success(listOf("fake-new-model"), testResult), viewModel.fetchState.value)
    }

    @Test
    fun cancellingAQueuedConnectivityTestDoesNotSendAndReleasesItsPlace() = runTest(dispatcher) {
        val limited = config.copy(maxConcurrentRequests = 1)
        val release = CompletableDeferred<Unit>()
        val holder = launch { limiter.withPermit(limited.id, 1) { release.await() } }
        runCurrent()
        val cancelled = async { viewModel.runModelTest(limited, "cancelled-model") }
        runCurrent()
        cancelled.cancel()
        cancelled.join()
        viewModel.fetchModels(limited)
        runCurrent()
        assertTrue(requests.isEmpty())
        release.complete(Unit)
        holder.join()
        runCurrent()
        assertEquals(1, requests.size)
        assertEquals(null, requests.single().model)
        assertTrue(viewModel.testResults.value.isEmpty())
    }

    @Test
    fun failedOrCancelledListTestsAlwaysClearTheirTestingStateAndKeepEarlierResults() = runTest(dispatcher) {
        viewModel.testModel(config.copy(maxConcurrentRequests = 1), "earlier-model")
        runCurrent()
        val cancellation = CancellationException("Synthetic service cancellation")
        coEvery { api.testModel(any(), any(), any(), any(), any(), "cancelled-model", any()) } throws cancellation
        viewModel.testModel(config.copy(maxConcurrentRequests = 1), "cancelled-model")
        runCurrent()
        assertEquals(mapOf("earlier-model" to testResult), viewModel.testResults.value)
        assertTrue(viewModel.testing.value.isEmpty())
        assertEquals(testResult, viewModel.runModelTest(config.copy(maxConcurrentRequests = 1), "later-model"))
    }

    @Test
    fun requestFiltersResetThePageAndCountAndRecordsUseTheSameSnapshot() = runTest(dispatcher) {
        callsCount.value = 25
        awaitStats { it.callsTotal == 25 }
        viewModel.setTokenStatsPage(2)
        awaitStats { it.callsPage == 2 }
        viewModel.setFilterCallKind("compaction")
        var state = awaitStats { it.filterCallKind == "compaction" }
        assertEquals(0, state.callsPage)
        assertEquals(10, state.recentCalls.size)
        assertTrue(state.recentCalls.all { it.record.kind == "compaction" })
        viewModel.setTokenStatsPage(1)
        awaitStats { it.callsPage == 1 }
        viewModel.setFilterCallStatus("cancelled")
        state = awaitStats { it.filterCallStatus == "cancelled" }
        assertEquals(0, state.callsPage)
        assertEquals(2L, state.filterRevision)
        assertTrue(state.recentCalls.all { it.record.kind == "compaction" && it.record.status == "cancelled" })
        io.mockk.verify { dao.getCallsCount(any(), null, null, "compaction", "cancelled") }
        io.mockk.verify { dao.getRecentCalls(any(), 10, 0, null, null, "compaction", "cancelled") }
        viewModel.clearTokenStatsFilters()
        state = awaitStats { it.filterRevision == 3L }
        assertEquals(null, state.filterCallKind)
        assertEquals(null, state.filterCallStatus)
        assertEquals(0, state.callsPage)
    }

    @Test
    fun shrinkingRecordsClampsThePersistedPageAndDoesNotJumpBackWhenRowsGrow() = runTest(dispatcher) {
        callsCount.value = 25
        awaitStats { it.callsTotal == 25 }
        viewModel.setTokenStatsPage(2)
        awaitStats { it.callsPage == 2 }
        callsCount.value = 11
        var state = awaitStats { it.callsTotal == 11 && it.callsPage == 1 }
        assertEquals(listOf(11L), state.recentCalls.map { it.record.id })
        callsCount.value = 25
        state = awaitStats { it.callsTotal == 25 }
        assertEquals(1, state.callsPage)
        callsCount.value = 0
        state = awaitStats { it.callsTotal == 0 }
        assertEquals(0, state.callsPage)
        assertTrue(state.recentCalls.isEmpty())
    }

    @Test
    fun rapidFilterRevisionsDiscardOlderRowsAndKeepTheLatestDimensionsTogether() = runTest(dispatcher) {
        callsCount.value = 12
        awaitStats { it.callsTotal == 12 }
        viewModel.setFilterProviderId("provider-a")
        viewModel.setFilterModel("model-a")
        viewModel.setFilterCallKind("chat")
        viewModel.setFilterCallStatus("error")
        viewModel.setFilterProviderId("provider-b")
        val state = awaitStats { it.filterRevision == 5L }
        assertEquals("provider-b", state.filterProviderId)
        assertEquals("model-a", state.filterModel)
        assertEquals("chat", state.filterCallKind)
        assertEquals("error", state.filterCallStatus)
        assertEquals(0, state.callsPage)
        assertTrue(state.recentCalls.all {
            it.record.providerId == "provider-b" && it.record.model == "model-a" &&
                it.record.kind == "chat" && it.record.status == "error"
        })
    }

    @Test
    fun repeatedListTestSubmissionsBeforeDispatchAndWhileRunningSendOnlyOneAttempt() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { api.testModel(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            calls++
            release.await()
            testResult
        }
        viewModel.testModel(config, "duplicate-model")
        viewModel.testModel(config, "duplicate-model")
        assertEquals(setOf("duplicate-model"), viewModel.testing.value)
        assertEquals(0, calls)
        runCurrent()
        assertEquals(1, calls)
        viewModel.testModel(config, "duplicate-model")
        runCurrent()
        assertEquals(1, calls)
        release.complete(Unit)
        runCurrent()
        assertEquals(testResult, viewModel.testResults.value["duplicate-model"])
        assertTrue(viewModel.testing.value.isEmpty())
        viewModel.testModel(config, "duplicate-model")
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun sameModelOnDifferentProvidersKeepsIndependentJobsAndTestingUntilBothFinish() = runTest(dispatcher) {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { api.testModel(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            calls++
            if (secondArg<String>() == "fake-other") second.await() else first.await()
            testResult
        }
        viewModel.testModel(config, "shared-model")
        viewModel.testModel(config.copy(id = "other", multiKeyEnabled = false, apiKey = "fake-other"), "shared-model")
        runCurrent()
        assertEquals(2, calls)
        first.complete(Unit)
        runCurrent()
        assertEquals(setOf("shared-model"), viewModel.testing.value)
        second.complete(Unit)
        runCurrent()
        assertTrue(viewModel.testing.value.isEmpty())
    }

    @Test
    fun clearingPageTestsCancelsQueuedPermitWithoutSendingOrBlockingTheNextRequest() = runTest(dispatcher) {
        val limited = config.copy(maxConcurrentRequests = 1)
        val release = CompletableDeferred<Unit>()
        val holder = launch { limiter.withPermit(limited.id, 1) { release.await() } }
        runCurrent()
        viewModel.testModel(limited, "cancelled-page-model")
        runCurrent()
        assertTrue(requests.isEmpty())
        viewModel.clearTestResults()
        runCurrent()
        assertTrue(viewModel.testing.value.isEmpty())
        assertTrue(viewModel.testResults.value.isEmpty())
        release.complete(Unit)
        holder.join()
        runCurrent()
        assertTrue(requests.isEmpty())
        assertEquals(testResult, viewModel.runModelTest(limited, "next-model"))
        assertEquals(listOf("next-model"), requests.map { it.model })
    }

    @Test
    fun clearingPageTestsCancelsActivePageRequestButLeavesDirectCallerOwnedRequestRunning() = runTest(dispatcher) {
        val directRelease = CompletableDeferred<Unit>()
        var pageCancelled = false
        coEvery { api.testModel(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            if (arg<String>(5) == "page-model") {
                try {
                    awaitCancellation()
                } finally {
                    pageCancelled = true
                }
            } else {
                directRelease.await()
                testResult
            }
        }
        viewModel.testModel(config, "page-model")
        val direct = async { viewModel.runModelTest(config, "direct-model") }
        runCurrent()
        viewModel.clearTestResults()
        runCurrent()
        assertTrue(pageCancelled)
        assertTrue(direct.isActive)
        assertTrue(viewModel.testing.value.isEmpty())
        directRelease.complete(Unit)
        assertEquals(testResult, direct.await())
        assertTrue(viewModel.testResults.value.isEmpty())
    }

    @Test
    fun lateCancelledAttemptCannotPublishOrRemoveTheReplacementJobForTheSameModel() = runTest(dispatcher) {
        val old = CompletableDeferred<ModelTestResult>()
        val replacement = CompletableDeferred<ModelTestResult>()
        val staleResult = testResult.copy(message = "Stale attempt")
        val newResult = testResult.copy(message = "Replacement attempt")
        var calls = 0
        coEvery { api.testModel(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            calls++
            if (calls == 1) withContext(NonCancellable) { old.await() } else replacement.await()
        }
        viewModel.testModel(config, "replacement-model")
        runCurrent()
        viewModel.clearTestResults()
        viewModel.testModel(config, "replacement-model")
        runCurrent()
        assertEquals(2, calls)
        old.complete(staleResult)
        runCurrent()
        assertTrue(viewModel.testResults.value.isEmpty())
        assertEquals(setOf("replacement-model"), viewModel.testing.value)
        viewModel.testModel(config, "replacement-model")
        runCurrent()
        assertEquals(2, calls)
        replacement.complete(newResult)
        runCurrent()
        assertEquals(mapOf("replacement-model" to newResult), viewModel.testResults.value)
        assertTrue(viewModel.testing.value.isEmpty())
    }

    @Test
    fun queuedListAttemptCopiesMutableKeysAndHeadersAtSubmission() = runTest(dispatcher) {
        val keys = config.apiKeys.toMutableList()
        val headers = config.customHeaders.toMutableMap()
        viewModel.testModel(config.copy(apiKeys = keys, customHeaders = headers), "snapshot-model")
        keys.clear()
        keys += ProviderKey("fake-later", baseUrl = "https://later.example.test/")
        headers.clear()
        runCurrent()
        assertRequest("https://first.example.test/custom", "fake-first", "snapshot-model")
        assertEquals(testResult, viewModel.testResults.value["snapshot-model"])
    }

    @Test
    fun queuedDirectAttemptKeepsHeadersAndKeyAddressFromTheSameSnapshot() = runTest(dispatcher) {
        val keys = config.apiKeys.toMutableList()
        val headers = config.customHeaders.toMutableMap()
        val limited = config.copy(apiKeys = keys, customHeaders = headers, maxConcurrentRequests = 1)
        val release = CompletableDeferred<Unit>()
        val holder = launch { limiter.withPermit(limited.id, 1) { release.await() } }
        runCurrent()
        val direct = async { viewModel.runModelTest(limited, "queued-snapshot-model") }
        runCurrent()
        keys.clear()
        headers.clear()
        release.complete(Unit)
        holder.join()
        assertEquals(testResult, direct.await())
        assertRequest("https://first.example.test/custom", "fake-first", "queued-snapshot-model")
        assertTrue(viewModel.testResults.value.isEmpty())
        assertTrue(viewModel.testing.value.isEmpty())
    }

    private suspend fun awaitStats(predicate: (TokenStatsUiState) -> Boolean): TokenStatsUiState =
        withContext(Dispatchers.Default) { withTimeout(5_000) { viewModel.tokenStats.first(predicate) } }

    private fun assertRequest(url: String, key: String, model: String? = null) {
        assertEquals(listOf(Request(url, key, config.type, config.useFullUrl,
            if (model != null) config.useResponseApi else null, model, config.customHeaders)), requests)
    }

    private data class Request(
        val baseUrl: String, val apiKey: String, val type: ProviderType, val fullUrl: Boolean,
        val responseApi: Boolean?, val model: String?, val headers: Map<String, String>
    )

    private fun createViewModel() = SettingsViewModel(
        context = RuntimeEnvironment.getApplication(), repository = providers, modelApiService = api,
        providerRequestConcurrencyLimiter = limiter,
        modelMetadataService = metadata, customModelMetadataStore = mockk(relaxed = true),
        logSettingsRepository = mockk(relaxed = true) { every { levelFlow } returns MutableStateFlow(LogLevel.NONE) },
        themeSettingsRepository = mockk(relaxed = true) {
            every { themeModeFlow } returns MutableStateFlow(AppThemeMode.AUTO)
            every { themePresetIdFlow } returns MutableStateFlow<String?>(null)
            every { dynamicColorFlow } returns MutableStateFlow(false)
            every { chatTextScaleFlow } returns MutableStateFlow(ThemeSettingsRepository.DEFAULT_CHAT_TEXT_SCALE)
        },
        chatBubbleSettingsRepository = mockk(relaxed = true) {
            every { userStyleFlow } returns MutableStateFlow(ChatBubbleStyle.ORIGINAL)
            every { assistantStyleFlow } returns MutableStateFlow(ChatBubbleStyle.DOCUMENT)
        },
        backgroundSettingsRepository = mockk(relaxed = true) {
            every { imagePathFlow } returns MutableStateFlow<String?>(null)
            every { alphaFlow } returns MutableStateFlow(BackgroundSettingsRepository.DEFAULT_ALPHA)
            every { chatImagePathFlow } returns MutableStateFlow<String?>(null)
            every { chatAlphaFlow } returns MutableStateFlow(BackgroundSettingsRepository.DEFAULT_CHAT_ALPHA)
        },
        keepaliveSettingsRepository = mockk(relaxed = true) { every { enabledFlow } returns MutableStateFlow(false) },
        screenOnSettingsRepository = mockk(relaxed = true) { every { enabledFlow } returns MutableStateFlow(false) },
        agentSoundSettingsRepository = mockk(relaxed = true) { every { enabledFlow } returns MutableStateFlow(false) },
        liveNotificationSettingsRepository = mockk(relaxed = true) { every { enabledFlow } returns MutableStateFlow(false) },
        approvalNotificationSettingsRepository = mockk(relaxed = true) { every { enabledFlow } returns MutableStateFlow(false) },
        generalSettingsRepository = mockk(relaxed = true) {
            every { typewriterCharsPerSecondFlow } returns MutableStateFlow(GeneralSettingsRepository.DEFAULT_TYPEWRITER_CHARS_PER_SECOND)
            every { autoExpandReasoningFlow } returns MutableStateFlow(false)
            every { sftpChannelLimitFlow } returns MutableStateFlow(GeneralSettingsRepository.DEFAULT_SFTP_CHANNEL_LIMIT)
            every { autoRemoveStaleModelsFlow } returns MutableStateFlow(false)
            every { startupSessionModeFlow } returns MutableStateFlow(StartupSessionMode.NEW_SESSION)
            every { firstByteTimeoutSecFlow } returns MutableStateFlow(300)
            every { streamIdleTimeoutSecFlow } returns MutableStateFlow(300)
            every { maxNetworkRetriesFlow } returns MutableStateFlow(0)
            every { enterToSendFlow } returns MutableStateFlow(false)
            every { compactionThresholdPercentFlow } returns MutableStateFlow(85)
            every { compactionReasoningEffortFlow } returns MutableStateFlow(ReasoningEffort.LOW)
            every { sendFileMaxSizeMbFlow } returns MutableStateFlow(100)
            every { goalMaxTurnsFlow } returns MutableStateFlow(50)
            every { goalMaxTokensFlow } returns MutableStateFlow(500_000)
            every { deleteExternalWorkspaceSessionsFlow } returns MutableStateFlow(false)
            every { promptsAnnouncementShownHashFlow } returns MutableStateFlow<String?>(null)
        },
        rootAccessSettingsRepository = mockk(relaxed = true) { every { state } returns MutableStateFlow(RootAccessState()) },
        rootCommandManager = mockk(relaxed = true), toolPermissionManager = mockk(relaxed = true),
        languageSettingsRepository = mockk(relaxed = true) { every { languageFlow } returns MutableStateFlow<String?>("en") },
        mcpConfigRepository = mockk(relaxed = true) { every { effectiveEntriesFlow } returns MutableStateFlow(emptyList()) },
        mcpManager = mockk(relaxed = true) { every { statuses } returns MutableStateFlow(emptyList()) },
        permissionRulesRepository = mockk(relaxed = true) {
            every { currentProjectNameFlow } returns MutableStateFlow<String?>(null)
            every { globalRulesFlow } returns MutableStateFlow(emptyList())
            every { currentProjectRulesFlow } returns MutableStateFlow(emptyList())
        },
        skillRepository = mockk(relaxed = true) {
            coEvery { readDefinitionSnapshot(any(), any()) } returns SkillRepository.DefinitionSnapshot("synthetic", emptyList(), emptySet())
        },
        agentDefinitionRepository = mockk(relaxed = true) {
            coEvery { readDefinitionSnapshot(any(), any()) } returns AgentDefinitionRepository.DefinitionSnapshot("synthetic", emptyList(), emptySet())
        },
        agentDefinitionConfigRepository = mockk(relaxed = true) { every { changes } returns MutableSharedFlow() },
        toolRegistry = mockk(relaxed = true),
        skillConfigRepository = mockk(relaxed = true) { every { changes } returns MutableSharedFlow() },
        visionModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow(""); every { modelFlow } returns MutableStateFlow("")
        },
        imageGenModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow(""); every { modelFlow } returns MutableStateFlow("")
        },
        compactionModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow(""); every { modelFlow } returns MutableStateFlow("")
        },
        titleModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow(""); every { modelFlow } returns MutableStateFlow("")
        },
        subagentTierSettingsRepository = mockk(relaxed = true) {
            every { selectionFlow(any()) } returns MutableStateFlow(SubagentTierSelection())
        },
        defaultModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow(""); every { modelFlow } returns MutableStateFlow("")
        },
        containerSettingsRepository = mockk(relaxed = true) {
            every { activeProfileIdFlow } returns MutableStateFlow("synthetic")
            every { defaultContainerIdFlow } returns MutableStateFlow("synthetic")
            every { customProfilesFlow } returns MutableStateFlow(emptyList())
            every { downloadedImagesFlow } returns MutableStateFlow(emptyList())
            every { announcementShownHashFlow } returns MutableStateFlow<String?>(null)
        },
        containerImageCatalog = mockk(relaxed = true) { every { catalog } returns MutableStateFlow(ContainerImageCatalogData()) },
        containerImageDownloader = mockk(relaxed = true), containerImageVersionProbe = mockk(relaxed = true),
        containerInstaller = mockk(relaxed = true), localRuntimeUserActions = mockk(relaxed = true),
        containerOsDetector = mockk(relaxed = true) { every { osMap } returns MutableStateFlow(emptyMap()) },
        executionModeRepository = mockk(relaxed = true), executionModeHolder = ExecutionModeHolder(),
        remoteSshConnection = mockk(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
            every { identityState } returns MutableStateFlow<RemoteConnectionIdentity?>(null)
        },
        remoteRepository = mockk(relaxed = true) { every { getConnections() } returns MutableStateFlow(emptyList()) },
        llmCallRecordDao = dao,
        modelCostCalculator = mockk(relaxed = true),
        updateCheckSettingsRepository = mockk(relaxed = true) {
            every { autoCheckEnabled } returns false; every { channel } returns UpdateChannel.STABLE; every { downloadMirror } returns ""
        },
        updateCheckService = mockk(relaxed = true), apkDownloader = mockk(relaxed = true), apkVerifier = mockk(relaxed = true),
        providerDashboardRunner = mockk(relaxed = true),
        terminalSettingsRepository = mockk(relaxed = true) { every { settingsFlow } returns MutableStateFlow(TerminalSettings()) },
        proxySettingsRepository = mockk(relaxed = true) { every { config } returns MutableStateFlow(ProxyConfig()) },
        definitionExecutionContextFactory = mockk(relaxed = true)
    )
}
