package com.aicode.feature.agent.domain.workflow

import android.content.Context
import android.os.SystemClock
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.RecoveryDaoFixture
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.OpenAIAdapter
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolOutputStore
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.toTransportString
import com.aicode.feature.devicedebug.domain.DeviceApproval
import com.aicode.feature.plugin.runtime.PluginBeforeTool
import com.aicode.feature.plugin.runtime.PluginHookDispatcher
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class WorkflowDeviceApprovalTest {
    private val registry = ToolRegistry()
    private val providers = mockk<AIProviderRepository>()
    private val prompts = mockk<SystemPromptProvider>()
    private val grants = mockk<SessionPermissionGrantRepository>(relaxed = true)
    private val permissions = ToolPermissionManager(grants)
    private val approval = DeviceApproval(permissions)
    private val policy = mockk<ToolPermissionPolicyEngine>()
    private val app = mockk<Context>()
    private val compactor = mockk<ContextCompactor>()
    private val outputStore = mockk<ToolOutputStore>()
    private val metadata = mockk<ModelMetadataService>()
    private val compactionSettings = mockk<CompactionModelSettingsRepository>()
    private val defaults = mockk<DefaultModelSettingsRepository>()
    private val hooks = mockk<PluginHookDispatcher>(relaxed = true)
    private val ledger = RecoveryDaoFixture()
    private val recovery = RecoveryRepository(ledger.dao)
    private val modelRequests = CopyOnWriteArrayList<List<AgentMessage>>()
    private val context = AgentContext(null, null, "/project", null, sessionId = "session")
    private lateinit var workflow: StatefulAgentWorkflow

    @Before
    fun prepare() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        mockkObject(FileLogger)
        every { FileLogger.memoryCheckpoint(any(), any(), any(), any()) } returns Unit
        mockkConstructor(OpenAIAdapter::class)
        every { prompts.build(any()) } returns "system"
        every { app.getString(any()) } answers { "resource:${firstArg<Int>()}" }
        every { app.getString(any(), *anyVararg()) } answers { "resource:${firstArg<Int>()}" }
        coEvery { policy.evaluate(any(), any(), any(), any()) } returns
            ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW)
        coEvery { defaults.getDefaultProviderId() } returns "provider"
        coEvery { defaults.getDefaultModel() } returns "model"
        coEvery { providers.getProviderById("provider") } returns AIProviderConfig(
            id = "provider", name = "test", type = ProviderType.OPENAI, apiKey = "test-key",
            baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model")
        )
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata("model", contextTokens = 100_000)
        coEvery { compactionSettings.getCompactionProviderId() } returns ""
        coEvery { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            CompactionResult(firstArg<List<AgentMessage>>(), false)
        }
        every { outputStore.process(any(), any(), any()) } answers { thirdArg<ToolResult>() }
        coEvery { hooks.beforeTool(any(), any(), any()) } answers { PluginBeforeTool(thirdArg()) }
        coEvery { hooks.afterTool(any(), any(), any()) } answers { thirdArg<ToolResult>() }
        workflow = StatefulAgentWorkflow(
            toolRegistry = registry, aiProviderRepository = providers,
            providerFactory = ProviderInstanceFactory(
                mockk(), mockk(), mockk(), metadata, mockk(relaxed = true),
                mockk { every { activeEntry(any(), any()) } returns ProviderKey("test-key") },
                ProviderRequestConcurrencyLimiter(), webSocketClient = mockk(relaxed = true),
                httpHooks = javax.inject.Provider { mockk<PluginHookDispatcher>(relaxed = true) }
            ),
            promptProvider = prompts, permissionManager = permissions, policyEngine = policy,
            contextCompactor = compactor, toolOutputStore = outputStore, modelMetadataService = metadata,
            compactionModelSettingsRepository = compactionSettings, titleModelSettingsRepository = mockk(),
            defaultModelSettingsRepository = defaults, generalSettingsRepository = mockk(relaxed = true),
            sessionUseCase = mockk { coEvery { getSessionById(any()) } returns null },
            messagePersistenceUseCase = mockk(), checkpointManager = mockk(relaxed = true),
            llmCallRecordDao = mockk(relaxed = true), agentNotificationCenter = AgentNotificationCenter(),
            eventInjector = mockk(), fileAccess = mockk(), appContext = app,
            rootCommandManager = mockk(), shizukuManager = mockk(), recoveryRepository = recovery,
            workspaceExecutionContextFactory = mockk {
                coEvery { freeze(any(), any()) } answers {
                    WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "device-review-test", mockk(), null, null) {}
                }
            }, pluginHooks = hooks
        )
    }

    @After
    fun cleanup() {
        unmockkConstructor(OpenAIAdapter::class)
        unmockkObject(FileLogger)
        unmockkStatic(SystemClock::class)
    }

    private fun tool(toolName: String, block: suspend (Map<String, JsonElement>, AgentContext) -> ToolResult): AgentTool =
        object : AgentTool() {
            override val name = toolName
            override val description = "test tool"
            override val parameters = emptyMap<String, ToolParameter>()
            override suspend fun execute(args: Map<String, JsonElement>): ToolResult = error("Context is required")
            override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult = block(args, context)
        }.also { registry.register(toolName, it) }

    private fun responses(vararg responses: AIResponse) {
        val pending = ArrayDeque(responses.toList())
        every { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) } answers {
            modelRequests += secondArg<List<AgentMessage>>().toList()
            flowOf<AIStreamChunk>(AIStreamChunk.Final(pending.removeFirst()))
        }
    }

    private suspend fun collect(
        tools: List<AgentTool>, current: AgentContext = context,
        onFinished: suspend (AgentEvent.ToolCallFinished) -> Boolean = { true },
    ): List<AgentEvent> {
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("test", current, tools).collect { event ->
            events += event
            val run = current.recoveryRunId
            when (event) {
                is AgentEvent.AssistantText -> {
                    if (run != null) assertTrue(recovery.commitAssistant(run, requireNotNull(event.recoveryStep), AgentMessageEntity(
                        event.messageId, "session", "ASSISTANT", event.content, 1,
                        toolCallsJson = event.toolCalls.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }
                    )))
                    event.persisted?.complete(Unit)
                }
                is AgentEvent.ToolCallFinished -> {
                    if (run != null) assertTrue(recovery.commitToolResult(run, AgentMessageEntity(
                        "tool_${event.id}", "session", "TOOL", event.result, 2,
                        toolCallId = event.id, toolName = event.toolName, toolArgs = event.argsPreview, isError = event.isError
                    )))
                    if (onFinished(event)) event.persisted?.complete(Unit)
                }
                else -> Unit
            }
        }
        return events
    }

    @Test
    fun nativeRejectionCancelsAndJoinsSiblingsPersistsRealResultsAndNeverCallsTheModelAgain() = runBlocking {
        withTimeout(10_000) {
            val siblingEntered = CompletableDeferred<Unit>()
            val siblingCancelled = CompletableDeferred<Unit>()
            val releaseCleanup = CompletableDeferred<Unit>()
            val completedPersisted = CompletableDeferred<Unit>()
            val completed = tool("completedSibling") { _, _ -> ToolResult.Success(JsonPrimitive("actual evidence")) }
            val sibling = tool("runningSibling") { _, _ ->
                siblingEntered.complete(Unit)
                try { awaitCancellation() } catch (cancelled: CancellationException) {
                    siblingCancelled.complete(Unit)
                    withContext(NonCancellable) { releaseCleanup.await() }
                    throw cancelled
                }
            }
            val device = tool("deviceInstall") { _, current ->
                siblingEntered.await()
                completedPersisted.await()
                approval.confirm(current, "deviceInstall", "Install", "APK") {}
                ToolResult.Success(JsonPrimitive("installed"))
            }
            val calls = listOf(ToolCall("done-call", completed.name, emptyMap()), ToolCall("active-call", sibling.name, emptyMap()),
                ToolCall("real-device-call", device.name, emptyMap()))
            responses(AIResponse("proposal", calls), AIResponse("must not be requested"))
            val request = recovery.enqueue("session", RecoveryRequestPayload("test", "/project"), "local")
            val run = requireNotNull(recovery.claim(request.id, "local"))
            val running = async {
                collect(listOf(completed, sibling, device), context.copy(recoveryRunId = run.id)) { event ->
                    if (event.id == "done-call") completedPersisted.complete(Unit)
                    true
                }
            }
            try {
                val review = permissions.pendingRequest.filterNotNull().first()
                assertNotEquals("real-device-call", review.id)
                assertTrue(review.reviewInApp)
                permissions.resolve(review.id, PermissionChoice.REJECT)
                siblingCancelled.await()
                assertFalse(running.isCompleted)
                releaseCleanup.complete(Unit)
                val events = running.await()
                val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
                assertEquals(calls.map { it.id }.toSet(), finished.map { it.id }.toSet())
                assertEquals(3, finished.size)
                assertEquals(ToolResult.Success(JsonPrimitive("actual evidence")).toTransportString(), finished.single { it.id == "done-call" }.result)
                assertFalse(finished.single { it.id == "done-call" }.isError)
                assertTrue(finished.single { it.id == "real-device-call" }.result.contains("USER_REJECTED"))
                assertTrue(finished.single { it.id == "active-call" }.result.contains("TOOL_CANCELLED"))
                assertTrue(finished.none { it.result.contains("TOOL_EXECUTION_FAILED") || it.result.contains("NOT_EXECUTED") })
                assertEquals("USER_REJECTED", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
                assertEquals(1, events.count { it is AgentEvent.TurnFinished })
                assertEquals(1, events.count { it is AgentEvent.Completed })
                assertTrue(events.last() is AgentEvent.Completed)
                assertEquals(1, modelRequests.size)
                assertNull(permissions.pendingRequest.value)
                assertTrue(ledger.tools.values.all { it.status == "FINISHED" })
                assertEquals("real-device-call", recovery.run(run.id)?.resumeSnapshot?.rejectedToolCallId)
                assertNull(recovery.beginStep(run.id))
                assertTrue(recovery.finish(run.id, RecoveryStatus.FAILED))
                assertEquals(RecoveryStatus.ABANDONED, recovery.request(request.id)?.status)
                assertNull(recovery.claim(request.id, "local", confirmed = true))
            } finally {
                releaseCleanup.complete(Unit)
                running.cancelAndJoin()
            }
        }
    }

    @Test
    fun rejectionPreservesASiblingResultAlreadyEmittedButAwaitingPersistence() = runBlocking {
        withTimeout(10_000) {
            val resultSeen = CompletableDeferred<AgentEvent.ToolCallFinished>()
            val completed = tool("completedSibling") { _, _ -> ToolResult.Success(JsonPrimitive("retained result")) }
            val device = tool("deviceSession") { _, current ->
                resultSeen.await()
                approval.confirm(current, "deviceSession", "Bind", "Target") {}
                ToolResult.Success(JsonPrimitive("bound"))
            }
            responses(AIResponse("proposal", listOf(ToolCall("completed", completed.name, emptyMap()), ToolCall("device", device.name, emptyMap()))))
            val running = async {
                collect(listOf(completed, device)) { event ->
                    if (event.id == "completed") { resultSeen.complete(event); false } else true
                }
            }
            try {
                val review = permissions.pendingRequest.filterNotNull().first()
                permissions.resolve(review.id, PermissionChoice.REJECT)
                val original = resultSeen.await()
                assertFalse(running.isCompleted)
                original.persisted?.complete(Unit)
                val events = running.await()
                assertEquals(1, events.filterIsInstance<AgentEvent.ToolCallFinished>().count { it.id == "completed" })
                assertFalse(original.isError)
                assertTrue(original.result.contains("retained result"))
                assertEquals("USER_REJECTED", events.filterIsInstance<AgentEvent.Failed>().single().reasonCode)
                assertEquals(1, modelRequests.size)
            } finally {
                if (resultSeen.isCompleted) resultSeen.await().persisted?.complete(Unit)
                running.cancelAndJoin()
            }
        }
    }

    @Test
    fun deviceInputIsKeptForExecutionButNeverShownInToolPreviewsOrActionTitles() = runBlocking {
        withTimeout(10_000) {
            val seen = CopyOnWriteArrayList<Map<String, JsonElement>>()
            val action = tool("deviceAction") { args, _ -> seen += args; ToolResult.Success(JsonPrimitive("action")) }
            val uiTest = tool("deviceUiTest") { args, _ -> seen += args; ToolResult.Success(JsonObject(mapOf("passed" to JsonPrimitive(true)))) }
            val secret = "private typed content"
            val steps = JsonArray(listOf(JsonObject(mapOf("text" to JsonPrimitive(secret)))))
            val args = mapOf("text" to JsonPrimitive(secret), "action" to JsonPrimitive("input"), "tool_title" to JsonPrimitive(secret))
            val testArgs = mapOf("steps" to steps, "tool_title" to JsonPrimitive(secret))
            responses(AIResponse("proposal", listOf(ToolCall("action", action.name, args), ToolCall("test", uiTest.name, testArgs))), AIResponse("done"))
            val events = collect(listOf(action, uiTest))
            assertTrue(seen.any { it["text"] == JsonPrimitive(secret) })
            assertTrue(seen.any { it["steps"] == steps })
            val previews = events.filterIsInstance<AgentEvent.ToolCallStarted>().map { it.argsPreview } +
                events.filterIsInstance<AgentEvent.ToolCallFinished>().mapNotNull { it.argsPreview }
            assertTrue(previews.none { it.contains(secret) })
            assertTrue(events.filterIsInstance<AgentEvent.ToolCallStarted>().all { it.actionTitle == null })
            assertTrue(events.filterIsInstance<AgentEvent.ToolCallFinished>().all { it.actionTitle == null })
            val test = events.filterIsInstance<AgentEvent.ToolCallFinished>().single { it.id == "test" }
            assertEquals(JsonPrimitive(1), Json.parseToJsonElement(requireNotNull(test.argsPreview)).jsonObject["steps"])
        }
    }

    @Test
    fun uiTestFailureAndMissingOrNonBooleanVerdictAreErrorCardsWithoutChangingEvidenceData() = runBlocking {
        withTimeout(10_000) {
            val values = listOf(JsonPrimitive(true), JsonPrimitive(false), JsonPrimitive("true"), null)
            for ((index, passed) in values.withIndex()) {
                val data = JsonObject(buildMap {
                    if (passed != null) put("passed", passed)
                    put("steps", JsonArray(emptyList()))
                    put("evidence", JsonPrimitive("retained evidence"))
                })
                val uiTest = tool("deviceUiTest") { _, _ -> ToolResult.Success(data) }
                responses(AIResponse("test", listOf(ToolCall("test-$index", uiTest.name, emptyMap()))), AIResponse("done"))
                val finished = collect(listOf(uiTest)).filterIsInstance<AgentEvent.ToolCallFinished>().single()
                assertEquals(index != 0, finished.isError)
                assertEquals(data, Json.parseToJsonElement(finished.result).jsonObject["data"])
            }
        }
    }

    @Test
    fun streamedDeviceInputIsRedactedBeforeEventsWhileOtherToolPreviewsStayUnchanged() = runBlocking {
        val events = mutableListOf<AgentEvent>()
        val stream = StatefulAgentWorkflow.StreamAccumulator(1_000L) { events += it }
        val secret = "private typed content"
        stream.onChunk(AIStreamChunk.ToolCallArgumentsDelta("action", "deviceAction", "{\"text\":\"$secret"))
        stream.onChunk(AIStreamChunk.ToolCallArgumentsDelta("action", "deviceAction", "{\"text\":\"$secret longer"))
        val action = JsonObject(mapOf("action" to JsonPrimitive("input"), "text" to JsonPrimitive(secret), "tool_title" to JsonPrimitive(secret)))
        stream.onChunk(AIStreamChunk.ToolCallArgumentsDelta("action", "deviceAction", action.toString()))
        stream.onChunk(AIStreamChunk.ToolCallArgumentsDelta("test", "deviceUiTest", "{\"steps\":[{\"text\":\"$secret"))
        val uiTest = JsonObject(mapOf("steps" to JsonArray(listOf(action)), "tool_title" to JsonPrimitive(secret)))
        stream.onChunk(AIStreamChunk.ToolCallArgumentsDelta("test", "deviceUiTest", uiTest.toString()))
        val devicePreviews = events.filterIsInstance<AgentEvent.ToolCallArgumentsPreview>()
        assertTrue(devicePreviews.none { it.accumulated.contains(secret) })
        assertEquals(1, devicePreviews.count { it.id == "action" && it.accumulated == "{}" })
        assertEquals(JsonObject(mapOf("action" to JsonPrimitive("input"))), Json.parseToJsonElement(devicePreviews.last { it.id == "action" }.accumulated))
        assertEquals(JsonObject(mapOf("steps" to JsonPrimitive(1))), Json.parseToJsonElement(devicePreviews.last { it.id == "test" }.accumulated))
        val ordinary = "{\"content\":\"$secret"
        stream.onChunk(AIStreamChunk.ToolCallArgumentsDelta("file", "writeFile", ordinary))
        assertEquals(ordinary, events.filterIsInstance<AgentEvent.ToolCallArgumentsPreview>().last().accumulated)
    }

    @Test
    fun permissionRejectionRedactsBothTheRejectedAndCancelledDeviceCardsWithoutExecutingThem() = runBlocking {
        withTimeout(10_000) {
            val action = tool("deviceAction") { _, _ -> error("Rejected action must not execute") }
            val test = tool("deviceUiTest") { _, _ -> error("Cancelled test must not execute") }
            val secret = "private typed content"
            val calls = listOf(
                ToolCall("action", action.name, mapOf("text" to JsonPrimitive(secret), "tool_title" to JsonPrimitive(secret))),
                ToolCall("test", test.name, mapOf("steps" to JsonArray(listOf(JsonObject(mapOf("text" to JsonPrimitive(secret))))), "tool_title" to JsonPrimitive(secret)))
            )
            coEvery { policy.evaluate(any(), any(), any(), any()) } returns
                ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ASK)
            responses(AIResponse("proposal", calls))
            val running = async { collect(listOf(action, test)) }
            try {
                val review = permissions.pendingRequest.filterNotNull().first()
                assertFalse(review.argsPreview.contains(secret))
                permissions.resolve(review.id, PermissionChoice.REJECT)
                val events = running.await()
                val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
                assertEquals(2, finished.size)
                assertTrue(finished.all { it.actionTitle == null && !it.argsPreview.orEmpty().contains(secret) })
                assertTrue(events.none { it is AgentEvent.ToolExecutionStarted })
                assertEquals(1, modelRequests.size)
                assertTrue(events.last() is AgentEvent.Completed)
            } finally { running.cancelAndJoin() }
        }
    }
}
