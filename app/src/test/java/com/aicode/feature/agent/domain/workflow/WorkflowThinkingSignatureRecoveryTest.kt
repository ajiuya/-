package com.aicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.aicode.R
import com.aicode.core.network.HttpRequestBodyTransformed
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.memory.ProjectMemoryIdentity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.ReasoningCapability
import com.aicode.feature.agent.domain.model.id
import com.aicode.feature.agent.domain.notification.AgentEventInjector
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.provider.RetryErrorInfo
import com.aicode.feature.agent.domain.provider.RetryErrorKind
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.aicode.feature.agent.domain.provider.ThinkingSignatureInvalidException
import com.aicode.feature.agent.domain.recovery.ChildStreamBinding
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.StreamRecoverySettings
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolOutputStore
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.toTransportString
import com.aicode.feature.plugin.runtime.PluginBeforeTool
import com.aicode.feature.plugin.runtime.PluginHookDispatcher
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.EOFException
import java.io.IOException
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class WorkflowThinkingSignatureRecoveryTest {
    private data class ModelRequest(
        val provider: AIProvider,
        val ordinal: Int,
        val sessionId: String?,
        val messages: List<AgentMessage>
    )

    private data class ClearAttempt(
        val sessionId: String,
        val runId: String,
        val step: RecoveryStep,
        val messageIds: List<String>
    )

    private data class CompactionRequest(val messages: List<AgentMessage>, val inputTokens: Int, val force: Boolean)

    private class Fixture {
        val registry = mockk<ToolRegistry>()
        val providers = mockk<AIProviderRepository>()
        val factory = mockk<ProviderInstanceFactory>()
        val prompts = mockk<SystemPromptProvider>()
        val policy = mockk<ToolPermissionPolicyEngine>()
        val compactor = mockk<ContextCompactor>()
        val outputStore = mockk<ToolOutputStore>()
        val metadata = mockk<ModelMetadataService>()
        val compactionSettings = mockk<CompactionModelSettingsRepository>()
        val defaultSettings = mockk<DefaultModelSettingsRepository>()
        val sessions = mockk<SessionUseCase>()
        val recovery = mockk<RecoveryRepository>()
        val settings = mockk<GeneralSettingsRepository>(relaxed = true)
        val persistence = MessagePersistenceUseCase(
            mockk(relaxed = true), mockk<AgentDatabase>(relaxed = true), recovery
        )
        val records = mockk<LlmCallRecordDao>()
        val notifications = AgentNotificationCenter()
        val hooks = mockk<PluginHookDispatcher>(relaxed = true)
        val requests = CopyOnWriteArrayList<ModelRequest>()
        val statistics = CopyOnWriteArrayList<LlmCallRecordEntity>()
        val clears = CopyOnWriteArrayList<ClearAttempt>()
        val acceptedClears = CopyOnWriteArrayList<ClearAttempt>()
        val begun = CopyOnWriteArrayList<Pair<String, RecoveryStep>>()
        val restarted = CopyOnWriteArrayList<Pair<String, RecoveryStep>>()
        val compactions = CopyOnWriteArrayList<CompactionRequest>()
        val operations = CopyOnWriteArrayList<String>()
        private val cursors = mutableMapOf<String, RecoveryStep>()
        var respond: (ModelRequest) -> Flow<AIStreamChunk> = { error("Unexpected request ${it.ordinal}") }
        var clearSnapshots: suspend (ClearAttempt) -> Boolean = { true }
        var compact: (List<AgentMessage>) -> List<AgentMessage> = { it }
        val context = AgentContext(
            currentFile = null,
            selectedCode = null,
            projectRoot = "/project",
            language = null,
            history = signedHistory(),
            sessionId = "session",
            inputMessageId = "input",
            recoveryRunId = "run"
        )
        val workflow = StatefulAgentWorkflow(
            toolRegistry = registry,
            aiProviderRepository = providers,
            providerFactory = factory,
            promptProvider = prompts,
            permissionManager = mockk(),
            policyEngine = policy,
            contextCompactor = compactor,
            toolOutputStore = outputStore,
            modelMetadataService = metadata,
            compactionModelSettingsRepository = compactionSettings,
            titleModelSettingsRepository = mockk(),
            defaultModelSettingsRepository = defaultSettings,
            generalSettingsRepository = settings,
            sessionUseCase = sessions,
            messagePersistenceUseCase = persistence,
            checkpointManager = mockk(relaxed = true),
            llmCallRecordDao = records,
            agentNotificationCenter = notifications,
            eventInjector = mockk<AgentEventInjector>(),
            fileAccess = mockk(),
            appContext = mockk {
                every { getString(any()) } returns "Deferred until plan approval"
                every { getString(R.string.agent_error_stream_eof) } returns "unexpected EOF"
                every { getString(R.string.chat_recovery_review) } returns "review required"
                every { getString(R.string.agent_llm_call_failed, any<String>()) } answers {
                    "LLM 调用失败: ${secondArg<Array<*>>().single()}"
                }
            },
            rootCommandManager = mockk(),
            shizukuManager = mockk(),
            recoveryRepository = recovery,
            pluginHooks = hooks,
            workspaceExecutionContextFactory = mockk {
                coEvery { freeze(any(), any()) } returns WorkspaceExecutionContext(
                    ExecutionMode.LOCAL_PROOT, "thinking-signature-test", mockk(), null, null
                ) {}
            }
        )

        init {
            val config = AIProviderConfig(
                id = "provider", name = "test", type = ProviderType.OPENAI, apiKey = "test-key",
                baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model")
            )
            every { prompts.build(any()) } returns "system"
            every { compactor.discardCheckpoint(any()) } answers { operations += "discard" }
            coEvery { sessions.getSessionById(any()) } answers {
                ChatSessionEntity(
                    id = firstArg(), title = "test", createdAt = 1L, updatedAt = 1L,
                    providerId = "provider", model = "model"
                )
            }
            coEvery { providers.getProviderById("provider") } returns config
            coEvery { defaultSettings.getDefaultProviderId() } returns "provider"
            coEvery { defaultSettings.getDefaultModel() } returns "model"
            coEvery { compactionSettings.getCompactionProviderId() } returns ""
            coEvery { metadata.resolve("provider", ProviderType.OPENAI, "model") } returns ModelMetadata(
                id = "model", providerId = "provider", contextTokens = 100_000,
                inputTokens = 80_000, outputTokens = 256, supportsTools = true, supportsVision = true
            )
            coEvery { factory.create(any(), any()) } answers { newProvider(secondArg()) }
            coEvery {
                compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                val request = CompactionRequest(firstArg<List<AgentMessage>>().toList(), arg(7), arg(3))
                compactions += request
                CompactionResult(compact(request.messages), compacted = false)
            }
            coEvery { recovery.beginStep(any()) } answers {
                val runId = firstArg<String>()
                val previous = cursors[runId]
                val next = RecoveryStep((previous?.step ?: 0) + 1, (previous?.revision ?: 0L) + 1L)
                cursors[runId] = next
                begun += runId to next
                operations += "begin"
                next
            }
            coEvery { recovery.restartStream(any(), any()) } answers {
                val runId = firstArg<String>()
                val previous = secondArg<RecoveryStep>()
                assertEquals(cursors[runId], previous)
                val next = previous.copy(revision = previous.revision + 1L)
                cursors[runId] = next
                restarted += runId to previous
                operations += "restart"
                next
            }
            coEvery { recovery.clearThinkingSnapshots(any(), any(), any(), any()) } coAnswers {
                val attempt = ClearAttempt(secondArg(), firstArg(), thirdArg(), arg<List<String>>(3).toList())
                clears += attempt
                operations += "clear:start"
                clearSnapshots(attempt).also { accepted ->
                    operations += "clear:end"
                    if (accepted) acceptedClears += attempt
                }
            }
            coEvery { recovery.isCurrent(any()) } returns true
            coEvery { recovery.saveDraft(any(), any(), any(), any()) } returns true
            coEvery { recovery.markToolWaitingApproval(any(), any()) } returns true
            coEvery { recovery.markToolStarted(any(), any()) } returns true
            coEvery { recovery.unboundNotifications("session", emptyList()) } returns emptyList()
            coEvery { policy.evaluate(any(), any(), any(), any()) } returns
                ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW)
            every { outputStore.process(any(), any(), any()) } answers { thirdArg<ToolResult>() }
            coEvery { hooks.beforeTool(any(), any(), any()) } answers { PluginBeforeTool(thirdArg()) }
            coEvery { hooks.afterTool(any(), any(), any()) } answers { thirdArg<ToolResult>() }
            coEvery { records.insert(any()) } answers { statistics += firstArg<LlmCallRecordEntity>() }
        }

        private fun newProvider(sessionId: String?): AIProvider {
            val provider = mockk<AIProvider>(relaxed = true)
            var capability: ReasoningCapability? = null
            var ordinal = 0
            every { provider.providerId } returns "provider"
            every { provider.model } returns "model"
            every { provider.useResponseApi } returns false
            every { provider.reasoningCapability } answers { capability }
            every { provider.reasoningCapability = any() } answers { capability = firstArg() }
            every { provider.completeStream(any(), any(), any(), any()) } answers {
                val request = ModelRequest(provider, ++ordinal, sessionId, secondArg<List<AgentMessage>>().toList())
                requests += request
                operations += "request"
                respond(request)
            }
            return provider
        }

        suspend fun collect(
            events: MutableList<AgentEvent>,
            requestContext: AgentContext = context,
            tools: List<AgentTool> = emptyList(),
            eventFlow: Flow<AgentEvent> = workflow.executeEvents("test", requestContext, tools),
            acknowledgeEvent: suspend (AgentEvent) -> Boolean = { true }
        ) {
            eventFlow.collect { event ->
                events += event
                if (acknowledgeEvent(event)) acknowledge(event, requestContext.sessionId)
            }
        }

        suspend fun acknowledge(event: AgentEvent, sessionId: String? = "session") {
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> {
                    sessionId?.let { notifications.ack(it, event.notificationSeqs) }
                    event.persisted?.complete(Unit)
                }
                else -> Unit
            }
        }

        fun enableContinuation(child: ChildStreamBinding? = null) {
            every { settings.streamRecoveryFlow } returns flowOf(
                StreamRecoverySettings(enabled = child == null, subagentsEnabled = child != null)
            )
            coEvery { recovery.reserveStreamContinuation("run", any(), "input", any(), any(), any(), any(), child) } answers {
                val previous = secondArg<RecoveryStep>()
                assertEquals(cursors["run"], previous)
                previous.copy(revision = previous.revision + 1).also { cursors["run"] = it }
            }
        }

        fun register(tool: AgentTool) {
            every { registry.getTool(tool.name) } returns tool
        }
    }

    private class CountingTool : AgentTool() {
        override val name = "fixtureRead"
        override val description = "Read an isolated fixture"
        override val parameters = emptyMap<String, ToolParameter>()
        val arguments = CopyOnWriteArrayList<Map<String, JsonElement>>()
        val result = ToolResult.Success(JsonPrimitive("fixture result"))

        override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
            arguments += args.toMap()
            return result
        }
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

    private companion object {
        fun signedHistory(): List<AgentMessage> {
            val call = ToolCall("previous-call", "readFile", mapOf("path" to JsonPrimitive("/fixture/previous.txt")))
            return listOf(
                AgentMessage.UserMessage(id = "previous-user", content = "Read the fixture"),
                signedAssistant("signed").copy(toolCalls = listOf(call)),
                AgentMessage.ToolResultMessage(
                    id = call.id, toolName = call.name, result = "previous full result",
                    modelResult = "previous model result", messageId = "previous-result-message"
                )
            )
        }

        fun signedAssistant(id: String) = AgentMessage.AssistantMessage(
            id = id, content = "body-$id", reasoning = "reasoning-$id", signature = "signature-$id",
            thinkingBlocksJson = "[{\"type\":\"thinking\",\"thinking\":\"reasoning-$id\",\"signature\":\"signature-$id\"}]"
        )

        fun signatureBody(message: String = "Invalid signature in thinking block"): String =
            "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"$message\"}}"

        fun httpFailure(code: Int, body: String) = HttpException(Response.error<Any>(code, body.toResponseBody()))

        fun signatureFailure(
            sourceIds: List<String> = listOf("signed"),
            fromMessageId: String? = "signed",
            rawBody: String? = signatureBody(),
            cause: Throwable = httpFailure(400, rawBody.orEmpty())
        ) = ThinkingSignatureInvalidException(
            sourceMessageIds = sourceIds,
            fromMessageId = fromMessageId,
            upstreamErrorBody = rawBody,
            cause = cause
        )

        fun rejected(error: Throwable): Flow<AIStreamChunk> = flow { throw error }

        fun completed(content: String = "recovered"): Flow<AIStreamChunk> = flowOf(
            AIStreamChunk.Final(AIResponse(content, inputTokens = 137, outputTokens = 29, cachedInputTokens = 11))
        )

        fun strip(messages: List<AgentMessage>, vararg ids: String): List<AgentMessage> = messages.map { message ->
            if (message is AgentMessage.AssistantMessage && message.id in ids) {
                message.copy(signature = "", thinkingBlocksJson = "")
            } else message
        }
    }

    @Test
    fun visibleBreakCreatesFreshContextOnlyAfterFragmentPersistence() = runBlocking {
        val f = Fixture()
        f.enableContinuation()
        f.respond = { request ->
            if (request.ordinal == 1) flow {
                emit(AIStreamChunk.ReasoningDelta("private interruption"))
                emit(AIStreamChunk.TextDelta("visible fragment"))
                throw IOException("stream was reset: CANCEL")
            } else completed("remaining text")
        }
        val events = mutableListOf<AgentEvent>()
        f.collect(events, f.context.copy(allowStreamRecovery = true)) { event ->
            if (event is AgentEvent.AssistantText && !event.finalAnswer) {
                assertEquals(1, f.requests.size)
                assertEquals("", event.reasoning)
            }
            true
        }
        assertCompleted(events)
        assertRecords(f, "error", "success")
        val messages = f.requests.last().messages
        assertEquals(f.requests.first().messages, messages.dropLast(2))
        assertEquals("visible fragment", (messages[messages.lastIndex - 1] as AgentMessage.AssistantMessage).content)
        assertTrue((messages.last() as AgentMessage.UserMessage).isTransient)
        assertFalse(messages.toString().contains("private interruption"))
        assertEquals(AgentEvent.StreamRecovery.CONTINUING, events.filterIsInstance<AgentEvent.Retrying>().single().recovery)
        assertEquals(listOf(false, true), events.filterIsInstance<AgentEvent.AssistantText>().map { it.finalAnswer })
    }

    @Test
    fun childContinuationRequiresItsOwnSettingAndCurrentStartAfterFragmentCommit() = runBlocking {
        for (scenario in listOf("active", "parent-stopped", "main-only", "missing-source", "missing-start")) {
            val f = Fixture()
            val binding = ChildStreamBinding("start", "spawn")
            f.enableContinuation(binding)
            if (scenario == "main-only") {
                every { f.settings.streamRecoveryFlow } returns flowOf(StreamRecoverySettings(enabled = true))
            }
            val capture = ProjectMemoryCapture(
                ProjectMemoryIdentity("local_proot", projectRoot = "/project", profileId = "fixture")
            ) {}
            var current = true
            coEvery { f.recovery.freezeInputSnapshot("run", any(), "input") } answers { secondArg<String>() }
            coEvery { f.recovery.isChildStreamCurrent("run", binding) } answers { current }
            f.respond = { request ->
                if (request.ordinal == 1) flow {
                    emit(AIStreamChunk.TextDelta("child fragment"))
                    throw EOFException()
                } else completed("done")
            }
            val events = mutableListOf<AgentEvent>()
            f.collect(events, f.context.copy(
                isSubagent = true, allowStreamRecovery = true, persistInputSnapshot = true,
                projectMemoryCapture = capture.takeUnless { scenario == "missing-source" },
                childStreamBinding = binding.takeUnless { scenario == "missing-start" }
            )) { event ->
                if (event is AgentEvent.AssistantText && !event.finalAnswer && scenario == "parent-stopped") current = false
                true
            }
            assertEquals("kind=EOF", f.statistics.first().errorMessage)
            assertEquals(scenario, if (scenario == "active") 2 else 1, f.requests.size)
            if (scenario == "active") {
                assertCompleted(events)
                val sent = f.requests.last().messages
                assertTrue((sent.last() as AgentMessage.UserMessage).isTransient)
                assertEquals("child fragment", (sent[sent.lastIndex - 1] as AgentMessage.AssistantMessage).content)
            } else {
                val expected = if (scenario == "parent-stopped") "review required" else "LLM 调用失败: unexpected EOF"
                assertEquals(scenario, expected, events.filterIsInstance<AgentEvent.Failed>().single().error)
            }
            coVerify(exactly = if (scenario in listOf("active", "parent-stopped")) 1 else 0) {
                f.recovery.reserveStreamContinuation("run", any(), "input", "child fragment", emptySet(), any(), any(), binding)
            }
        }
    }

    @Test
    fun continuationCannotOutliveItsSourceOrTheRunningJob() = runBlocking {
        withTimeout(20_000) {
            for (cancel in listOf(false, true)) {
                val f = Fixture()
                f.enableContinuation()
                var current = true
                val capture = ProjectMemoryCapture(
                    ProjectMemoryIdentity("local_proot", projectRoot = "/project", profileId = "fixture")
                ) { if (!current) throw CancellationException("expired") }
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                f.respond = { flow {
                    emit(AIStreamChunk.TextDelta("fragment"))
                    throw IOException("connection reset")
                } }
                coEvery { f.recovery.reserveStreamContinuation(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    RecoveryStep(1, 2L)
                }
                val events = mutableListOf<AgentEvent>()
                val job = launch {
                    f.collect(events, f.context.copy(allowStreamRecovery = true, projectMemoryCapture = capture))
                }
                entered.await()
                if (cancel) job.cancel() else current = false
                release.complete(Unit)
                job.join()
                assertTrue(job.isCancelled)
                assertEquals(1, f.requests.size)
                assertAborted(events)
            }
        }
    }

    @Test
    fun oneContinuationBudgetCannotTurnIntoAReplayLoop() = runBlocking {
        val f = Fixture()
        f.enableContinuation()
        every { f.settings.streamRecoveryFlow } returns flowOf(StreamRecoverySettings(enabled = true, limit = 1))
        f.respond = { flow {
            emit(AIStreamChunk.TextDelta("fragment"))
            throw IOException("broken pipe")
        } }
        val events = mutableListOf<AgentEvent>()
        f.collect(events, f.context.copy(allowStreamRecovery = true))
        assertEquals(2, f.requests.size)
        assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().single().attempt)
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
        assertTrue(events.filterIsInstance<AgentEvent.AssistantText>().none { it.finalAnswer })
    }

    @Test
    fun interruptedAfterToolDoesNotRunAnIdenticalNewProposal() = runBlocking {
        val f = Fixture()
        f.enableContinuation()
        val tool = CountingTool()
        f.register(tool)
        val call = ToolCall("original", tool.name, mapOf("path" to JsonPrimitive("/fixture/file")))
        f.respond = { request ->
            when (request.ordinal) {
                1 -> flowOf(AIStreamChunk.Final(AIResponse("", listOf(call))))
                2 -> flow {
                    emit(AIStreamChunk.ReasoningDelta("interrupted"))
                    throw IOException("connection reset")
                }
                3 -> flowOf(AIStreamChunk.Final(AIResponse("", listOf(call.copy(id = "new")))))
                else -> error("unexpected extra generation")
            }
        }
        val events = mutableListOf<AgentEvent>()
        f.collect(events, f.context.copy(allowStreamRecovery = true), listOf(tool))
        assertEquals(3, f.requests.size)
        assertEquals(1, tool.arguments.size)
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
        assertEquals(1, events.filterIsInstance<AgentEvent.ToolExecutionStarted>().size)
        assertTrue(f.requests.last().messages.any { it is AgentMessage.ToolResultMessage && it.id == call.id })
    }

    @Test
    fun disabledChildIncompleteToolsAndFirstContentFailureStayManual() = runBlocking {
        for (scenario in listOf("disabled", "child", "tool", "empty", "arguments", "revoked")) {
            val f = Fixture()
            f.enableContinuation()
            if (scenario == "disabled") every { f.settings.streamRecoveryFlow } returns flowOf(StreamRecoverySettings())
            if (scenario == "revoked") coEvery {
                f.recovery.reserveStreamContinuation(any(), any(), any(), any(), any(), any(), any())
            } returns null
            f.respond = { flow {
                if (scenario != "empty") emit(AIStreamChunk.TextDelta("partial"))
                if (scenario == "tool") emit(AIStreamChunk.ToolCallDeclared("Bash"))
                if (scenario == "arguments") emit(AIStreamChunk.ToolCallArgumentsDelta("c", "Bash", "{"))
                throw IOException("stream was reset: CANCEL")
            } }
            val events = mutableListOf<AgentEvent>()
            f.collect(events, f.context.copy(allowStreamRecovery = true, isSubagent = scenario == "child"))
            assertEquals(scenario, 1, f.requests.size)
            assertTrue(scenario, events.none { it is AgentEvent.Retrying })
            assertEquals(scenario, 1, events.filterIsInstance<AgentEvent.Failed>().size)
        }
    }

    private fun assertCompleted(events: List<AgentEvent>) {
        assertTrue(events.filterIsInstance<AgentEvent.Failed>().toString(), events.none { it is AgentEvent.Failed })
        assertEquals(1, events.filterIsInstance<AgentEvent.Completed>().size)
        assertSame(AgentEvent.Completed, events.last())
    }

    private fun assertFailed(events: List<AgentEvent>, error: Throwable) {
        val failed = events.filterIsInstance<AgentEvent.Failed>().single()
        assertEquals("LLM 调用失败: ${error.message}", failed.error)
        assertNull(failed.reasonCode)
        assertEquals(listOf(failed, AgentEvent.Completed), events.takeLast(2))
        assertEquals(1, events.filterIsInstance<AgentEvent.Completed>().size)
    }

    private fun assertAborted(events: List<AgentEvent>) {
        assertTrue(events.none {
            it is AgentEvent.Completed || it is AgentEvent.Failed || it is AgentEvent.AssistantText || it is AgentEvent.TurnFinished
        })
    }

    private fun assertRecords(fixture: Fixture, vararg statuses: String) {
        assertEquals(statuses.toList(), fixture.statistics.map { it.status })
        assertEquals(fixture.requests.size, fixture.statistics.size)
        assertTrue(fixture.statistics.all { it.kind == "chat" && it.providerId == "provider" && it.model == "model" })
        assertEquals(fixture.requests.map { it.sessionId }, fixture.statistics.map { it.sessionId })
    }

    private fun assertNoRecovery(fixture: Fixture) {
        assertTrue(fixture.clears.isEmpty())
        assertTrue(fixture.acceptedClears.isEmpty())
        verify(exactly = 0) { fixture.compactor.discardCheckpoint(any()) }
    }

    private suspend fun captureFailure(block: suspend () -> Unit): Throwable {
        try {
            block()
        } catch (failure: Throwable) {
            return failure
        }
        throw AssertionError("Expected collection to throw")
    }

    @Test
    fun recoveryWaitsForPersistenceThenRetriesTheSameStepAndPreservesTheTranscript() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val image = AgentImage("image/png", "aW1hZ2U=", "/fixture/image.png")
            val history = f.context.history.map { message ->
                when (message) {
                    is AgentMessage.AssistantMessage -> message.copy(inputTokens = 50_000, images = listOf(image))
                    is AgentMessage.ToolResultMessage -> message.copy(images = listOf(image))
                    is AgentMessage.UserMessage -> message.copy(images = listOf(image))
                }
            }
            val context = f.context.copy(history = history, lastInputTokens = 50_000)
            val error = signatureFailure()
            val clearEntered = CompletableDeferred<ClearAttempt>()
            val releaseClear = CompletableDeferred<Unit>()
            val finalAssistant = CompletableDeferred<AgentEvent.AssistantText>()
            f.clearSnapshots = { attempt ->
                clearEntered.complete(attempt)
                releaseClear.await()
                true
            }
            f.respond = { if (it.ordinal == 1) rejected(error) else completed() }
            val events = mutableListOf<AgentEvent>()
            val collector = launch {
                f.collect(events, context) { event ->
                    if (event is AgentEvent.AssistantText) {
                        finalAssistant.complete(event)
                        false
                    } else true
                }
            }

            val attempt = clearEntered.await()
            assertEquals(ClearAttempt("session", "run", RecoveryStep(1, 1L), listOf("signed")), attempt)
            assertEquals(1, f.requests.size)
            assertTrue(f.statistics.isEmpty())
            assertTrue(f.restarted.isEmpty())
            verify(exactly = 0) { f.compactor.discardCheckpoint(any()) }
            assertEquals(history, context.history)
            releaseClear.complete(Unit)
            val assistant = finalAssistant.await()
            yield()
            assertFalse(collector.isCompleted)
            assertNotNull(assistant.persisted)
            assertEquals(RecoveryStep(1, 2L), assistant.recoveryStep)
            assertEquals("recovered", assistant.content)
            assertEquals(listOf("error"), f.statistics.map { it.status })
            f.acknowledge(assistant)
            collector.join()

            assertCompleted(events)
            assertEquals(2, f.requests.size)
            assertSame(f.requests[0].provider, f.requests[1].provider)
            assertEquals(strip(f.requests[0].messages, "signed"), f.requests[1].messages)
            val replayed = f.requests[1].messages.filterIsInstance<AgentMessage.AssistantMessage>().single()
            val original = history.filterIsInstance<AgentMessage.AssistantMessage>().single()
            assertEquals(original.copy(signature = "", thinkingBlocksJson = ""), replayed)
            assertEquals(history.filterIsInstance<AgentMessage.ToolResultMessage>(), f.requests[1].messages.filterIsInstance<AgentMessage.ToolResultMessage>())
            assertEquals(listOf("previous-call"), replayed.toolCalls.map { it.id })
            assertEquals(listOf("previous-call"), f.requests[1].messages.filterIsInstance<AgentMessage.ToolResultMessage>().map { it.id })
            assertEquals(history, context.history)
            assertEquals("signature-signed", original.signature)
            assertTrue(original.thinkingBlocksJson.isNotEmpty())
            assertTrue(events.none { it is AgentEvent.ToolCallStarted || it is AgentEvent.ToolCallFinished })
            assertEquals(listOf("run" to RecoveryStep(1, 1L)), f.begun.toList())
            assertEquals(listOf("run" to RecoveryStep(1, 1L)), f.restarted.toList())
            assertEquals(listOf("begin", "request", "clear:start", "clear:end", "discard", "restart", "request"), f.operations.toList())
            verify(exactly = 1) { f.compactor.discardCheckpoint("session") }
            val expectedEstimate = ContextTokenEstimator.estimate("system", f.requests[1].messages, emptyList())
            val usages = events.filterIsInstance<AgentEvent.ContextUsage>()
            assertTrue(usages.first().inputTokens >= 50_000)
            assertEquals(expectedEstimate, usages[1].inputTokens)
            assertTrue(usages[1].estimated)
            assertEquals(expectedEstimate, f.compactions[1].inputTokens)
            assertTrue(f.compactions.none { it.force })
            assertRecords(f, "error", "success")
            assertEquals(error.message, f.statistics[0].errorMessage)
            assertNull(f.statistics[1].errorMessage)
            assertEquals(listOf(0, 137), f.statistics.map { it.inputTokens })
            assertEquals(listOf(0, 29), f.statistics.map { it.outputTokens })
            assertEquals(listOf(0, 11), f.statistics.map { it.cachedInputTokens })
            assertEquals(assistant.messageId, events.filterIsInstance<AgentEvent.TurnFinished>().single().messageId)
        }
    }

    @Test
    fun anotherSignatureFailureStopsAfterTwoRequestsEvenWithAnUnmodifiedSignedMessage() = runBlocking {
        withTimeout(30_000) {
            for (sessionId in listOf("session", null)) {
                val f = Fixture()
                val untouched = signedAssistant("still-signed")
                val context = f.context.copy(
                    history = f.context.history + untouched,
                    sessionId = sessionId,
                    recoveryRunId = if (sessionId == null) null else "run"
                )
                val first = signatureFailure()
                val second = signatureFailure(listOf(untouched.id), untouched.id)
                f.respond = { if (it.ordinal == 1) rejected(first) else rejected(second) }
                val events = mutableListOf<AgentEvent>()

                f.collect(events, context)

                assertFailed(events, second)
                assertEquals(2, f.requests.size)
                assertEquals(strip(f.requests[0].messages, "signed"), f.requests[1].messages)
                assertEquals(untouched, f.requests[1].messages.filterIsInstance<AgentMessage.AssistantMessage>().last())
                if (sessionId == null) {
                    assertNoRecovery(f)
                    assertTrue(f.begun.isEmpty() && f.restarted.isEmpty())
                } else {
                    assertEquals(listOf(listOf("signed")), f.clears.map { it.messageIds })
                    assertEquals(1, f.restarted.size)
                }
                assertTrue(events.none { it is AgentEvent.AssistantText })
                assertRecords(f, "error", "error")
                assertEquals(listOf(first.message, second.message), f.statistics.map { it.errorMessage })
            }
        }
    }

    @Test
    fun recoveryOnlyClearsSnapshotBearingSourceMessagesAtOrAfterTheLocator() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val before = signedAssistant("before")
            val locator = signedAssistant("locator")
            val signatureOnly = signedAssistant("signature-only").copy(thinkingBlocksJson = "")
            val excluded = signedAssistant("not-in-request-sources")
            val snapshotOnly = signedAssistant("snapshot-only").copy(signature = "")
            val empty = signedAssistant("already-empty").copy(signature = "", thinkingBlocksJson = "")
            val history = listOf(before, locator, signatureOnly, excluded, snapshotOnly, empty)
            val error = signatureFailure(
                listOf(before.id, signatureOnly.id, snapshotOnly.id, empty.id, "missing-source", signatureOnly.id),
                locator.id
            )
            f.respond = { if (it.ordinal == 1) rejected(error) else completed("filtered recovery") }
            val events = mutableListOf<AgentEvent>()

            f.collect(events, f.context.copy(history = history))

            assertCompleted(events)
            assertEquals(listOf("signature-only", "snapshot-only"), f.clears.single().messageIds)
            assertEquals(strip(f.requests[0].messages, "signature-only", "snapshot-only"), f.requests[1].messages)
            assertEquals(before, f.requests[1].messages.first())
            assertEquals(excluded, f.requests[1].messages.single { it.id == excluded.id })
            assertEquals(empty, f.requests[1].messages.single { it.id == empty.id })
            assertEquals(history, f.requests[0].messages.dropLast(1))
            assertTrue(signatureOnly.signature.isNotEmpty() && snapshotOnly.thinkingBlocksJson.isNotEmpty())
            assertEquals("filtered recovery", events.filterIsInstance<AgentEvent.AssistantText>().single().content)
            assertRecords(f, "error", "success")
        }
    }

    @Test
    fun missingLocatorOrSourcesWithoutChangeableAssistantSnapshotsDoNotRetry() = runBlocking {
        withTimeout(30_000) {
            val cases = listOf(
                "missing locator" to signatureFailure(listOf("signed"), "deleted-message"),
                "empty sources" to signatureFailure(emptyList(), null),
                "missing source" to signatureFailure(listOf("not-in-history"), null),
                "non assistant sources" to signatureFailure(listOf("previous-user", "previous-result-message"), null),
                "non assistant locator" to signatureFailure(listOf("signed"), "previous-result-message"),
                "source before locator" to signatureFailure(listOf("signed"), "after"),
                "unsigned locator" to signatureFailure(listOf("signed"), "empty"),
                "already empty snapshot" to signatureFailure(listOf("empty"), null)
            )
            for ((label, error) in cases) {
                val f = Fixture()
                val empty = signedAssistant("empty").copy(signature = "", thinkingBlocksJson = "")
                val context = f.context.copy(history = f.context.history + empty + signedAssistant("after"))
                f.respond = { rejected(error) }
                val events = mutableListOf<AgentEvent>()

                f.collect(events, context)

                assertFailed(events, error)
                assertEquals(label, 1, f.requests.size)
                assertEquals(context.history, f.requests.single().messages.dropLast(1))
                assertNoRecovery(f)
                assertTrue(f.restarted.isEmpty())
                assertRecords(f, "error")
                assertEquals(error.message, f.statistics.single().errorMessage)
            }
        }
    }

    @Test
    fun sourceSnapshotsAbsentFromTheCompactedRequestAreNotClearedOrUsedAsLocators() = runBlocking {
        withTimeout(30_000) {
            for (locatorOutsideRequest in listOf(false, true)) {
                val f = Fixture()
                val omitted = signedAssistant("not-sent")
                val context = f.context.copy(history = f.context.history + omitted)
                f.compact = { messages -> messages.filterNot { it.id == omitted.id } }
                val error = signatureFailure(listOf("signed", omitted.id), if (locatorOutsideRequest) omitted.id else "signed")
                f.respond = { if (it.ordinal == 1) rejected(error) else completed() }
                val events = mutableListOf<AgentEvent>()

                f.collect(events, context)

                assertTrue(f.requests.all { request -> request.messages.none { it.id == omitted.id } })
                assertEquals(omitted, context.history.last())
                if (locatorOutsideRequest) {
                    assertFailed(events, error)
                    assertEquals(1, f.requests.size)
                    assertNoRecovery(f)
                    assertRecords(f, "error")
                } else {
                    assertCompleted(events)
                    assertEquals(listOf("signed"), f.clears.single().messageIds)
                    assertEquals(strip(f.requests[0].messages, "signed"), f.requests[1].messages)
                    assertEquals(omitted, f.compactions[1].messages.single { it.id == omitted.id })
                    assertRecords(f, "error", "success")
                }
            }
        }
    }

    @Test
    fun aPersistedSessionWithoutAnOwnedRecoveryRunCannotUseMemoryOnlyRecovery() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val error = signatureFailure()
            f.respond = { rejected(error) }
            val events = mutableListOf<AgentEvent>()

            f.collect(events, f.context.copy(recoveryRunId = null))

            assertFailed(events, error)
            assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
            assertNoRecovery(f)
            assertTrue(f.begun.isEmpty() && f.restarted.isEmpty())
            assertRecords(f, "error")
        }
    }

    @Test
    fun aSessionlessTurnCanRecoverInMemoryWithoutPersistenceOrRecoverySteps() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val error = signatureFailure(
                fromMessageId = null,
                rawBody = signatureBody("messages.1.content.0: Invalid `signature` in `thinking` block")
            )
            f.respond = { if (it.ordinal == 1) rejected(error) else completed() }
            val events = mutableListOf<AgentEvent>()

            f.collect(events, f.context.copy(sessionId = null, recoveryRunId = null))

            assertCompleted(events)
            assertEquals(2, f.requests.size)
            assertEquals(strip(f.requests[0].messages, "signed"), f.requests[1].messages)
            assertTrue(f.clears.isEmpty())
            assertTrue(f.begun.isEmpty() && f.restarted.isEmpty())
            verify(exactly = 0) { f.compactor.discardCheckpoint(any()) }
            assertNull(events.filterIsInstance<AgentEvent.AssistantText>().single().recoveryStep)
            assertRecords(f, "error", "success")
            assertTrue(f.statistics.all { it.sessionId == null })
        }
    }

    @Test
    fun ordinaryFailuresIncludingTheSameErrorTextDoNotClearThinkingSnapshots() = runBlocking {
        withTimeout(30_000) {
            for (error in listOf(
                IOException("fixture connection failure"),
                IllegalStateException("Invalid signature in thinking block"),
                StreamApiException("invalid_request_error", "ordinary malformed request")
            )) {
                val f = Fixture()
                f.respond = { rejected(error) }
                val events = mutableListOf<AgentEvent>()

                f.collect(events)

                assertFailed(events, error)
                assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
                assertNoRecovery(f)
                assertTrue(f.restarted.isEmpty())
                assertTrue(f.compactions.none { it.force })
                assertRecords(f, "error")
                val kind = when (error) {
                    is StreamApiException -> "STREAM_API_ERROR"
                    is IOException -> "NETWORK"
                    else -> "UNKNOWN"
                }
                assertEquals("kind=$kind", f.statistics.single().errorMessage)
            }
        }
    }

    @Test
    fun aTypedExceptionWithoutARecognizedDirectHttp400CauseCannotTriggerRecovery() = runBlocking {
        withTimeout(30_000) {
            val ordinaryBody = signatureBody("ordinary malformed tool arguments")
            val errors = listOf(
                signatureFailure(cause = IOException("not an HTTP exception")),
                signatureFailure(cause = IllegalStateException("wrapped HTTP error", httpFailure(400, signatureBody()))),
                signatureFailure(cause = httpFailure(403, signatureBody())),
                signatureFailure(cause = httpFailure(500, signatureBody())),
                signatureFailure(rawBody = ordinaryBody, cause = httpFailure(400, ordinaryBody)),
                signatureFailure(rawBody = null),
                signatureFailure(rawBody = "not JSON")
            )
            for (error in errors) {
                val f = Fixture()
                f.respond = { rejected(error) }
                val events = mutableListOf<AgentEvent>()

                f.collect(events)

                assertFailed(events, error)
                assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
                assertNoRecovery(f)
                assertTrue(f.restarted.isEmpty())
                assertRecords(f, "error")
                assertEquals(error.message, f.statistics.single().errorMessage)
            }
        }
    }

    @Test
    fun aSignatureRejectionAfterAnHttpHookChangesTheBodyCannotTriggerRecovery() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val body = signatureBody()
            val request = Request.Builder()
                .url("https://example.invalid/v1/messages")
                .tag(HttpRequestBodyTransformed::class.java, HttpRequestBodyTransformed)
                .build()
            val rawResponse = okhttp3.Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(400)
                .message("Bad Request")
                .build()
            val error = signatureFailure(
                sourceIds = listOf("signed"),
                fromMessageId = "signed",
                rawBody = body,
                cause = HttpException(Response.error<Any>(body.toResponseBody(), rawResponse))
            )
            f.respond = { rejected(error) }
            val events = mutableListOf<AgentEvent>()

            f.collect(events)

            assertFailed(events, error)
            assertEquals(1, f.requests.size)
            assertEquals(
                f.context.history + AgentMessage.UserMessage(id = f.context.inputMessageId, content = "test"),
                f.requests.single().messages
            )
            assertEquals(signedHistory(), f.context.history)
            assertNoRecovery(f)
            coVerify(exactly = 0) { f.recovery.clearThinkingSnapshots(any(), any(), any(), any()) }
            assertTrue(f.restarted.isEmpty())
            assertTrue(events.none {
                it is AgentEvent.AssistantText || it is AgentEvent.Retrying || it is AgentEvent.KeySwitched
            })
            assertRecords(f, "error")
            assertEquals(error.message, f.statistics.single().errorMessage)
            assertEquals(0, f.statistics.single().retryCount)
        }
    }

    @Test
    fun textReasoningToolProposalsAndFinalEachPreventSignatureRecovery() = runBlocking {
        withTimeout(30_000) {
            val chunks = listOf(
                AIStreamChunk.TextDelta("partial text"),
                AIStreamChunk.TextDelta(" "),
                AIStreamChunk.ReasoningDelta("partial reasoning"),
                AIStreamChunk.ReasoningDelta(" "),
                AIStreamChunk.ToolCallDeclared("fixtureRead"),
                AIStreamChunk.ToolCallArgumentsDelta("proposed", "fixtureRead", ""),
                AIStreamChunk.Final(AIResponse("", inputTokens = 23, outputTokens = 7))
            )
            for (chunk in chunks) {
                val f = Fixture()
                val error = signatureFailure()
                f.respond = { flow { emit(chunk); throw error } }
                val events = mutableListOf<AgentEvent>()

                f.collect(events)

                assertFailed(events, error)
                assertEquals(chunk.toString(), 1, f.requests.size)
                assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
                assertNoRecovery(f)
                assertTrue(f.restarted.isEmpty())
                assertTrue(events.none { it is AgentEvent.ToolExecutionStarted || it is AgentEvent.ToolCallFinished })
                when (chunk) {
                    is AIStreamChunk.TextDelta -> {
                        assertEquals(chunk.text, events.filterIsInstance<AgentEvent.AssistantDelta>().last().accumulated)
                        coVerify(atLeast = 1) { f.recovery.saveDraft("run", RecoveryStep(1, 1L), chunk.text, any()) }
                    }
                    is AIStreamChunk.ReasoningDelta -> assertEquals(chunk.text, events.filterIsInstance<AgentEvent.ReasoningDelta>().last().accumulated)
                    is AIStreamChunk.ToolCallDeclared -> assertEquals(chunk.name, events.filterIsInstance<AgentEvent.ToolCallPreparing>().single().toolName)
                    is AIStreamChunk.ToolCallArgumentsDelta -> {
                        val preview = events.filterIsInstance<AgentEvent.ToolCallArgumentsPreview>().single()
                        assertEquals(chunk.id, preview.id)
                        assertEquals(chunk.accumulated, preview.accumulated)
                    }
                    is AIStreamChunk.Final -> assertEquals(chunk.response.inputTokens, f.statistics.single().inputTokens)
                    else -> throw AssertionError("Unexpected fixture chunk")
                }
                assertTrue(events.none { it is AgentEvent.AssistantText })
                assertRecords(f, "error")
            }
        }
    }

    @Test
    fun networkRetriesAndKeySwitchesCannotErasePreviouslyObservedContent() = runBlocking {
        withTimeout(30_000) {
            val content = listOf(
                AIStreamChunk.TextDelta("discarded text"),
                AIStreamChunk.ReasoningDelta("discarded reasoning"),
                AIStreamChunk.ToolCallDeclared("fixtureRead"),
                AIStreamChunk.ToolCallArgumentsDelta("proposed", "fixtureRead", "{\"path\":")
            )
            val resets = listOf(
                AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.TIMEOUT)),
                AIStreamChunk.KeySwitched(2, 2)
            )
            for (chunk in content) for (reset in resets) {
                val f = Fixture()
                val error = signatureFailure()
                f.respond = { flow { emit(chunk); emit(reset); throw error } }
                val events = mutableListOf<AgentEvent>()

                f.collect(events)

                assertFailed(events, error)
                assertEquals("$chunk followed by $reset", 1, f.requests.size)
                assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
                assertNoRecovery(f)
                assertEquals(listOf("run" to RecoveryStep(1, 1L)), f.restarted.toList())
                assertTrue(events.none { it is AgentEvent.AssistantText })
                when (reset) {
                    is AIStreamChunk.Retrying -> assertEquals(reset.attempt, events.filterIsInstance<AgentEvent.Retrying>().single().attempt)
                    is AIStreamChunk.KeySwitched -> assertEquals(reset.newIndex, events.filterIsInstance<AgentEvent.KeySwitched>().single().newIndex)
                    else -> throw AssertionError("Unexpected fixture reset")
                }
                assertRecords(f, "error")
                assertEquals(if (reset is AIStreamChunk.Retrying) 1 else 0, f.statistics.single().retryCount)
                assertEquals(error.message, f.statistics.single().errorMessage)
            }
        }
    }

    @Test
    fun emptyDeltasAndPrecontentRetriesStillRecoverUsingTheLatestStreamRevision() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val error = signatureFailure()
            f.respond = { request ->
                if (request.ordinal == 1) flow {
                    emit(AIStreamChunk.TextDelta(""))
                    emit(AIStreamChunk.ReasoningDelta(""))
                    emit(AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.TIMEOUT)))
                    emit(AIStreamChunk.KeySwitched(2, 2))
                    throw error
                } else completed()
            }
            val events = mutableListOf<AgentEvent>()

            f.collect(events)

            assertCompleted(events)
            assertEquals(ClearAttempt("session", "run", RecoveryStep(1, 3L), listOf("signed")), f.clears.single())
            assertEquals(listOf(RecoveryStep(1, 1L), RecoveryStep(1, 2L), RecoveryStep(1, 3L)), f.restarted.map { it.second })
            assertEquals(1, f.begun.size)
            assertEquals(RecoveryStep(1, 4L), events.filterIsInstance<AgentEvent.AssistantText>().single().recoveryStep)
            assertEquals(strip(f.requests[0].messages, "signed"), f.requests[1].messages)
            assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().size)
            assertEquals(1, events.filterIsInstance<AgentEvent.KeySwitched>().size)
            assertRecords(f, "error", "success")
            assertEquals(listOf(1, 0), f.statistics.map { it.retryCount })
        }
    }

    @Test
    fun aRejectedPersistenceFenceCancelsWithoutRetryOrCheckpointChanges() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            f.respond = { rejected(signatureFailure()) }
            f.clearSnapshots = { false }
            val events = mutableListOf<AgentEvent>()

            val failure = captureFailure { f.collect(events) }

            assertTrue(failure.toString(), failure is CancellationException)
            assertEquals("Thinking recovery owner is no longer current", failure.message)
            assertAborted(events)
            assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
            assertEquals(listOf("signed"), f.clears.single().messageIds)
            assertTrue(f.acceptedClears.isEmpty() && f.restarted.isEmpty())
            verify(exactly = 0) { f.compactor.discardCheckpoint(any()) }
            assertRecords(f, "error")
        }
    }

    @Test
    fun aSqlFailureWhileClearingSnapshotsEscapesWithoutRetryingOrReportingSuccess() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val sqlFailure = SQLException("fixture snapshot update failed")
            val error = signatureFailure()
            f.respond = { rejected(error) }
            f.clearSnapshots = { throw sqlFailure }
            val events = mutableListOf<AgentEvent>()

            val failure = captureFailure { f.collect(events) }

            assertTrue(failure.toString(), failure is SQLException)
            assertEquals(sqlFailure.message, failure.message)
            assertAborted(events)
            assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
            assertEquals(listOf("signed"), f.clears.single().messageIds)
            assertTrue(f.acceptedClears.isEmpty() && f.restarted.isEmpty())
            verify(exactly = 0) { f.compactor.discardCheckpoint(any()) }
            assertRecords(f, "error")
            assertEquals(error.message, f.statistics.single().errorMessage)
        }
    }

    @Test
    fun cancellingWhilePersistenceIsSuspendedCannotStartARecoveryRequest() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.respond = { rejected(signatureFailure()) }
            f.clearSnapshots = {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                true
            }
            val events = mutableListOf<AgentEvent>()
            val collector = launch { f.collect(events) }
            entered.await()

            collector.cancel(CancellationException("fixture collector cancelled"))
            release.complete(Unit)
            collector.join()

            assertTrue(collector.isCancelled)
            assertAborted(events)
            assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
            assertEquals(1, f.clears.size)
            assertTrue(f.restarted.isEmpty())
            verify(exactly = 0) { f.compactor.discardCheckpoint(any()) }
            assertRecords(f, "error")
        }
    }

    @Test
    fun aSourceThatExpiresBeforeOrDuringPersistenceCannotStartARecoveryRequest() = runBlocking {
        withTimeout(30_000) {
            for (expiresDuringPersistence in listOf(false, true)) {
                val f = Fixture()
                var current = true
                val capture = ProjectMemoryCapture(
                    ProjectMemoryIdentity("local_proot", projectRoot = "/project", profileId = "fixture")
                ) { if (!current) throw CancellationException("fixture source expired") }
                f.respond = { flow {
                    if (!expiresDuringPersistence) current = false
                    throw signatureFailure()
                } }
                f.clearSnapshots = {
                    current = false
                    true
                }
                val events = mutableListOf<AgentEvent>()

                val failure = captureFailure { f.collect(events, f.context.copy(projectMemoryCapture = capture)) }

                assertTrue(failure.toString(), failure is CancellationException)
                assertEquals("fixture source expired", failure.message)
                assertAborted(events)
                assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
                assertEquals(if (expiresDuringPersistence) 1 else 0, f.clears.size)
                assertTrue(f.restarted.isEmpty())
                verify(exactly = 0) { f.compactor.discardCheckpoint(any()) }
                assertRecords(f, "error")
            }
        }
    }

    @Test
    fun losingTheRecoveryOwnerBeforeRestartDoesNotOpenANewStepOrSendAgain() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val error = signatureFailure()
            f.respond = { rejected(error) }
            coEvery { f.recovery.restartStream("run", RecoveryStep(1, 1L)) } returns null
            val events = mutableListOf<AgentEvent>()

            val failure = captureFailure { f.collect(events) }

            assertTrue(failure.toString(), failure is CancellationException)
            assertEquals("Recovery request is no longer current", failure.message)
            assertAborted(events)
            assertEquals(f.context.history, f.requests.single().messages.dropLast(1))
            assertEquals(listOf("run" to RecoveryStep(1, 1L)), f.begun.toList())
            coVerify(exactly = 1) { f.recovery.restartStream("run", RecoveryStep(1, 1L)) }
            assertEquals(listOf("signed"), f.acceptedClears.single().messageIds)
            verify(exactly = 1) { f.compactor.discardCheckpoint("session") }
            assertRecords(f, "error")
            assertEquals(error.message, f.statistics.single().errorMessage)
        }
    }

    @Test
    fun recoveringAfterAnExecutedToolRevisesThePendingStepWithoutExecutingTheToolAgain() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val tool = CountingTool()
            f.register(tool)
            val call = ToolCall("current-call", tool.name, mapOf("path" to JsonPrimitive("/fixture/current.txt")))
            var rejectedAssistantId: String? = null
            f.respond = { request ->
                when (request.ordinal) {
                    1 -> flowOf(AIStreamChunk.Final(AIResponse(
                        "read the current fixture", listOf(call), reasoning = "current reasoning", signature = "current signature",
                        thinkingBlocksJson = "[{\"type\":\"thinking\",\"signature\":\"current signature\"}]", inputTokens = 101
                    )))
                    2 -> {
                        val assistant = request.messages.filterIsInstance<AgentMessage.AssistantMessage>().last()
                        rejectedAssistantId = assistant.id
                        rejected(signatureFailure(listOf(assistant.id), assistant.id))
                    }
                    else -> completed("finished after tool recovery")
                }
            }
            val events = mutableListOf<AgentEvent>()

            f.collect(events, tools = listOf(tool))

            assertCompleted(events)
            assertEquals(3, f.requests.size)
            assertEquals(listOf(call.arguments), tool.arguments.toList())
            assertEquals(listOf(call.id), events.filterIsInstance<AgentEvent.ToolCallStarted>().map { it.id })
            assertEquals(listOf(call.id), events.filterIsInstance<AgentEvent.ToolExecutionStarted>().map { it.id })
            val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
            assertEquals(call.id, finished.id)
            assertFalse(finished.isError)
            assertEquals(tool.result.toTransportString(), finished.result)
            assertEquals(strip(f.requests[1].messages, requireNotNull(rejectedAssistantId)), f.requests[2].messages)
            val assistant = f.requests[2].messages.filterIsInstance<AgentMessage.AssistantMessage>().last()
            assertEquals("read the current fixture", assistant.content)
            assertEquals("current reasoning", assistant.reasoning)
            assertEquals(listOf(call), assistant.toolCalls)
            assertTrue(assistant.signature.isEmpty() && assistant.thinkingBlocksJson.isEmpty())
            val results = f.requests[2].messages.drop(f.requests[2].messages.indexOf(assistant) + 1)
                .filterIsInstance<AgentMessage.ToolResultMessage>()
            assertEquals(listOf(call.id), results.map { it.id })
            assertEquals(listOf(tool.name), results.map { it.toolName })
            assertEquals(listOf(tool.result.toTransportString()), results.map { it.result })
            assertEquals(listOf(RecoveryStep(1, 1L), RecoveryStep(2, 2L)), f.begun.map { it.second })
            assertEquals(listOf("run" to RecoveryStep(2, 2L)), f.restarted.toList())
            assertEquals(RecoveryStep(2, 2L), f.clears.single().step)
            assertEquals(listOf(RecoveryStep(1, 1L), RecoveryStep(2, 3L)), events.filterIsInstance<AgentEvent.AssistantText>().map { it.recoveryStep })
            assertEquals("signature-signed", f.requests[2].messages.filterIsInstance<AgentMessage.AssistantMessage>().first().signature)
            assertRecords(f, "success", "error", "success")
            assertEquals(listOf(101, 0, 137), f.statistics.map { it.inputTokens })
        }
    }

    @Test
    fun twoCollectorsOfTheSameColdFlowHaveIndependentRecoveryBudgetsAndTranscripts() = runBlocking {
        withTimeout(30_000) {
            val f = Fixture()
            val entered = Channel<AIProvider>(Channel.UNLIMITED)
            val release = CompletableDeferred<Unit>()
            f.respond = { request ->
                if (request.ordinal == 1) flow {
                    entered.send(request.provider)
                    release.await()
                    throw signatureFailure()
                } else completed()
            }
            val context = f.context.copy(sessionId = null, recoveryRunId = null)
            val shared = f.workflow.executeEvents("test", context, emptyList())
            val firstEvents = mutableListOf<AgentEvent>()
            val secondEvents = mutableListOf<AgentEvent>()
            val first = launch { f.collect(firstEvents, context, eventFlow = shared) }
            val second = launch { f.collect(secondEvents, context, eventFlow = shared) }
            val firstProvider = entered.receive()
            val secondProvider = entered.receive()
            assertNotSame(firstProvider, secondProvider)
            release.complete(Unit)
            first.join()
            second.join()

            assertCompleted(firstEvents)
            assertCompleted(secondEvents)
            assertEquals(4, f.requests.size)
            val perCollector = f.requests.groupBy { it.provider }
            assertEquals(2, perCollector.size)
            perCollector.values.forEach { requests ->
                assertEquals(listOf(1, 2), requests.map { it.ordinal })
                assertEquals(context.history, requests[0].messages.dropLast(1))
                assertEquals(strip(requests[0].messages, "signed"), requests[1].messages)
            }
            assertEquals("signature-signed", context.history.filterIsInstance<AgentMessage.AssistantMessage>().single().signature)
            assertTrue(f.clears.isEmpty() && f.begun.isEmpty() && f.restarted.isEmpty())
            assertEquals(2, f.statistics.count { it.status == "error" })
            assertEquals(2, f.statistics.count { it.status == "success" })
            assertTrue(f.statistics.all { it.kind == "chat" && it.sessionId == null })
            assertEquals(2, f.statistics.count { it.inputTokens == 137 && it.outputTokens == 29 })
        }
    }
}
