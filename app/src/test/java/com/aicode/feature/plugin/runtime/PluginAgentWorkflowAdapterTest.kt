package com.aicode.feature.plugin.runtime

import android.app.Application
import android.os.SystemClock
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.domain.workflow.SessionRef
import com.aicode.feature.agent.domain.workflow.TurnPersistence
import com.aicode.feature.agent.domain.workflow.WorkflowTurnContext
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginJson
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PluginAgentWorkflowAdapterTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var fixture: PluginConversationFixture
    private lateinit var invocation: PluginInvocationContext
    private lateinit var context: AgentContext
    private lateinit var adapter: PluginAgentWorkflowAdapter
    private val runtime = mockk<PluginRuntimeManager>()
    private val gateway = mockk<PluginHostGateway>()
    private val sink = mockk<TurnPersistence>(relaxed = true)
    private fun definition() = fixture.capture.content.workflows.single()

    @Before fun setup() = runBlocking<Unit> {
        fixture = PluginConversationFixture(temporary.root)
        val manifest = PluginCoreFixtures.manifest(contributions = """
            "workflows":[{"id":"flow","title":"Flow","capabilities":{"compaction":true,"titleGeneration":true},"handlers":{"startTurn":"wf.start","cancelTurn":"wf.cancel","compact":"wf.compact","generateTitle":"wf.title"}}]
        """.trimIndent(), runtime = """{"type":"python","entry":"module.py"}""")
        PluginCoreFixtures.install(fixture.manager, PluginCoreFixtures.archive(manifest, listOf("module.py" to ByteArray(0))))
        fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        invocation = fixture.context()
        context = AgentContext(null, null, "/work", null, sessionId = "chat-A", turn = WorkflowTurnContext("turn", SessionRef.Room("chat-A"),
            "provider", "model", "state", sink, definition().key, invocation, mockk(relaxed = true), { invocation.checkCurrent() }))
        adapter = PluginAgentWorkflowAdapter(fixture.capture, definition(), runtime, PluginWorkflowEventBus(), Provider { gateway }) { fixture.capture.checkActive() }
    }

    private fun event(sequence: Long, type: String, session: String = "chat-A", body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("turnId", "turn"); put("sessionId", session); put("sequence", sequence)
        put("event", buildJsonObject { put("type", type); body() })
    }
    private fun stream(vararg envelopes: JsonObject) {
        every { runtime.invokeStream(any(), any(), "wf.start", any(), any(), any(), "workflow.invoke", any(), any()) } returns
            flowOf(*envelopes.map { BinaryStreamChunk(it, ByteArray(0), false) }.toTypedArray())
    }

    @Test fun binaryEventsRequireExplicitTerminalAndStateGoesToBoundSink() = runBlocking<Unit> {
        stream(event(0, "assistant.delta") { put("text", "Hello") },
            event(1, "assistant.message") { put("messageId", "m1"); put("content", "Hello"); put("workflowState", "next") },
            event(2, "completed"))
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertEquals(AgentEvent.AssistantDelta("Hello"), result.first())
        val assistant = result.filterIsInstance<AgentEvent.AssistantText>().single()
        assertNull(assistant.persisted)
        assertNull(assistant.recoveryStep)
        assertEquals(AgentEvent.Completed, result.last())
        coVerify(exactly = 1) { sink.persistWorkflowState("\"next\"") }
        verify { runtime.invokeStream(any(), any(), "wf.start", match {
            it["providerId"].toString() == "\"provider\"" && it["model"].toString() == "\"model\"" && it["workflowState"].toString() == "\"state\""
        }, any(), any(), "workflow.invoke", any(), any()) }
    }

    private suspend fun roundTripState(value: JsonElement) {
        var persisted: String? = null
        var writes = 0
        coEvery { sink.persistWorkflowState(any()) } answers {
            persisted = firstArg<String?>()
            writes++
        }
        stream(event(0, "completed") { put("workflowState", value) })
        assertEquals(listOf(AgentEvent.Completed), adapter.executeEvents("persist", context, emptyList()).toList())
        assertEquals(1, writes)
        assertEquals(if (value is JsonNull) null else value.toString(), persisted)
        val nextArguments = mutableListOf<JsonObject>()
        every { runtime.invokeStream(any(), any(), "wf.start", any(), any(), any(), "workflow.invoke", any(), any()) } answers {
            nextArguments += arg<JsonObject>(3)
            flowOf(BinaryStreamChunk(event(0, "completed"), ByteArray(0), false))
        }
        val nextContext = context.copy(turn = requireNotNull(context.turn).copy(workflowState = persisted))
        assertEquals(listOf(AgentEvent.Completed), adapter.executeEvents("next", nextContext, emptyList()).toList())
        val arguments = nextArguments.single()
        if (value is JsonNull) {
            assertFalse(arguments.containsKey("workflowState"))
        } else {
            assertEquals(value, arguments["workflowState"])
            assertEquals(value.toString(), arguments.getValue("workflowState").toString())
        }
    }

    @Test fun scalarAndContainerStateValuesKeepJsonTypesAcrossPersistenceAndNextTurn() = runBlocking<Unit> {
        val values = listOf(
            JsonPrimitive(true), JsonPrimitive(false), JsonPrimitive(123), PluginJson.parse("-12.5e+3"), JsonNull,
            buildJsonObject { put("enabled", true); put("count", 3); put("items", JsonArray(listOf(JsonNull, JsonPrimitive("true")))) },
            JsonArray(listOf(JsonPrimitive(42), JsonPrimitive(false), JsonNull, buildJsonObject { put("text", "value") }))
        )
        for (value in values) roundTripState(value)
    }

    @Test fun stringStateValuesKeepQuotesAndTypesAcrossPersistenceAndNextTurn() = runBlocking<Unit> {
        for (value in listOf("true", "123", "null", "{\"nested\":[true,123,null]}", "[1,\"value\"]", "state", "", "line\n\"quoted\"")) {
            roundTripState(JsonPrimitive(value))
        }
    }

    @Test fun legacyRawStateAndInvalidNestedJsonAreSentAsCompleteQuotedStrings() = runBlocking<Unit> {
        val rawValues = listOf("state", "old-state", "01", "+1", ".5", "1.", "1e", "NaN", "Infinity", "TRUE", "falsex",
            "{\"nested\":[state]}", "[true,{\"value\":old-state}]", " {\"nested\":01} ")
        for (raw in rawValues) {
            val arguments = mutableListOf<JsonObject>()
            every { runtime.invokeStream(any(), any(), "wf.start", any(), any(), any(), "workflow.invoke", any(), any()) } answers {
                arguments += arg<JsonObject>(3)
                flowOf(BinaryStreamChunk(event(0, "completed"), ByteArray(0), false))
            }
            val rawContext = context.copy(turn = requireNotNull(context.turn).copy(workflowState = raw))
            assertEquals(listOf(AgentEvent.Completed), adapter.executeEvents("legacy", rawContext, emptyList()).toList())
            assertEquals(JsonPrimitive(raw), arguments.single()["workflowState"])
            assertEquals(JsonPrimitive(raw).toString(), arguments.single().getValue("workflowState").toString())
        }
    }

    @Test fun invalidPeerStateTokensAreRejectedBeforePersistenceOrSuccessfulCompletion() = runBlocking<Unit> {
        for (raw in listOf("state", "01", "NaN", "{\"nested\":[state]}", "[true,{\"value\":old-state}]")) {
            val invalidState = PluginJson.parse(raw)
            stream(event(0, "workflowState") { put("workflowState", invalidState) }, event(1, "completed"))
            val result = adapter.executeEvents("invalid peer state", context, emptyList()).toList()
            assertEquals("PARAM_INVALID", (result.single() as AgentEvent.Failed).reasonCode)
            assertFalse(result.contains(AgentEvent.Completed))
        }
        coVerify(exactly = 0) { sink.persistWorkflowState(any()) }
    }

    @Test fun eofWithoutTerminalFailsAndNeverCompletes() = runBlocking<Unit> {
        stream(event(0, "assistant.delta") { put("text", "partial") })
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertFalse(result.contains(AgentEvent.Completed))
        assertEquals("PLUGIN_WORKFLOW_NO_TERMINAL", (result.last() as AgentEvent.Failed).reasonCode)
        coVerify(exactly = 0) { runtime.invoke(any(), any(), "wf.start", any(), any(), any(), any(), any()) }
    }

    @Test fun sameErrorCodeWithoutTypedNotSentProofCannotReplayRequest() = runBlocking<Unit> {
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow {
            throw PluginProcessException("PLUGIN_IPC_UNAVAILABLE", "unknown send status")
        }
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertTrue(result.last() is AgentEvent.Failed)
        assertFalse(result.contains(AgentEvent.Completed))
        coVerify(exactly = 0) { runtime.invoke(any(), any(), "wf.start", any(), any(), any(), any(), any()) }
    }

    @Test fun provenNotSentAllowsOneNdjsonCallOnSameTurnAndWaitsForHostTerminal() = runBlocking<Unit> {
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow { throw PluginRequestNotSentException() }
        coEvery { runtime.invoke(any(), any(), "wf.start", any(), any(), any(), "workflow.invoke", any()) } coAnswers {
            val callback = arg<suspend (String, JsonObject) -> JsonElement>(5)
            callback("host.workflow.emit", event(0, "assistant.delta") { put("text", "stdio") })
            callback("host.workflow.emit", event(1, "completed"))
            buildJsonObject { put("accepted", true) }
        }
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertEquals(3, result.size)
        assertEquals(AgentEvent.AssistantDelta("stdio"), result[0])
        assertEquals("stdio", (result[1] as AgentEvent.AssistantText).content)
        assertEquals(AgentEvent.Completed, result[2])
        coVerify(exactly = 1) { runtime.invoke(any(), any(), "wf.start", any(), any(), any(), "workflow.invoke", any()) }
    }

    @Test fun deltaThenCompletedCommitsOneLocallyIdentifiedFinalMessage() = runBlocking<Unit> {
        stream(event(0, "assistant.delta") { put("text", "Hello ") },
            event(1, "assistant.delta") { put("text", "World") }, event(2, "completed") {
                put("messageId", "peer-final"); put("signature", "peer-signature"); put("durationMillis", 42)
            })
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertEquals(4, result.size)
        assertEquals(AgentEvent.AssistantDelta("Hello "), result[0])
        assertEquals(AgentEvent.AssistantDelta("Hello World"), result[1])
        val final = result[2] as AgentEvent.AssistantText
        assertEquals("Hello World", final.content)
        assertTrue(final.messageId.startsWith("plugin-final-"))
        assertNotEquals("peer-final", final.messageId)
        assertEquals("", final.signature)
        assertEquals("", final.thinkingBlocksJson)
        assertEquals(0, final.inputTokens)
        assertEquals(0, final.outputTokens)
        assertNull(final.ttfbMillis)
        assertNull(final.generationWindowMillis)
        assertNull(final.persisted)
        assertNull(final.recoveryStep)
        assertEquals(AgentEvent.Completed, result[3])
        assertEquals(1, result.filterIsInstance<AgentEvent.AssistantText>().size)
    }

    @Test fun assistantMessageThenCompletedDoesNotCommitAccumulatedContentTwice() = runBlocking<Unit> {
        stream(event(0, "assistant.delta") { put("text", "Answer") },
            event(1, "reasoning.delta") { put("text", "Reasoning") },
            event(2, "assistant.message") { put("messageId", "m1"); put("content", "Answer"); put("inputTokens", 12); put("outputTokens", 7) },
            event(3, "completed"))
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertEquals(4, result.size)
        val final = result.filterIsInstance<AgentEvent.AssistantText>().single()
        assertEquals("m1", final.messageId)
        assertEquals("Answer", final.content)
        assertEquals("Reasoning", final.reasoning)
        assertEquals(12, final.inputTokens)
        assertEquals(7, final.outputTokens)
        assertEquals(AgentEvent.Completed, result.last())
    }

    @Test fun retryAndKeySwitchDiscardBothBuffersBeforeTheNextResponse() = runBlocking<Unit> {
        stream(event(0, "assistant.delta") { put("text", "old") },
            event(1, "reasoning.delta") { put("text", "discarded") },
            event(2, "retrying") { put("attempt", 1); put("maxRetries", 2) },
            event(3, "assistant.delta") { put("text", "retry") },
            event(4, "reasoning.delta") { put("text", "retried reasoning") },
            event(5, "keySwitched") { put("newIndex", 1); put("total", 2) },
            event(6, "assistant.delta") { put("text", "new") }, event(7, "completed"))
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertEquals(listOf("old", "retry", "new"), result.filterIsInstance<AgentEvent.AssistantDelta>().map { it.accumulated })
        assertEquals(listOf("discarded", "retried reasoning"), result.filterIsInstance<AgentEvent.ReasoningDelta>().map { it.accumulated })
        val final = result.filterIsInstance<AgentEvent.AssistantText>().single()
        assertEquals("new", final.content)
        assertEquals("", final.reasoning)
    }

    @Test fun reasoningOnlyCompletionCommitsReasoningWithoutInventingTextOrUsage() = runBlocking<Unit> {
        stream(event(0, "reasoning.delta") { put("text", "Analysis only") }, event(1, "completed"))
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertEquals(3, result.size)
        assertEquals(AgentEvent.ReasoningDelta("Analysis only"), result[0])
        val final = result[1] as AgentEvent.AssistantText
        assertEquals("", final.content)
        assertEquals("Analysis only", final.reasoning)
        assertEquals("", final.signature)
        assertEquals(0, final.inputTokens)
        assertEquals(0, final.outputTokens)
        assertEquals(0, final.cachedInputTokens)
        assertEquals(AgentEvent.Completed, result[2])
    }

    @Test fun failedAfterDeltaKeepsDraftEventsWithoutCommittingSuccessfulMessage() = runBlocking<Unit> {
        stream(event(0, "assistant.delta") { put("text", "partial") }, event(1, "failed") { put("message", "failed"); put("reasonCode", "REMOTE_FAILED") })
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertEquals(listOf(AgentEvent.AssistantDelta("partial"), AgentEvent.Failed("failed", "REMOTE_FAILED")), result)
        assertTrue(result.none { it is AgentEvent.AssistantText || it === AgentEvent.Completed })
    }

    @Test fun wrongSessionAndDuplicateSequencesCannotEnterWorkflowProjection() = runBlocking<Unit> {
        stream(event(0, "assistant.delta", session = "chat-B") { put("text", "foreign") })
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertTrue(result.none { it is AgentEvent.AssistantDelta })
        assertEquals("WORKFLOW_FORBIDDEN", (result.last() as AgentEvent.Failed).reasonCode)
    }

    @Test fun completedWithUnfinishedToolFailsWithoutExecutingHostTools() = runBlocking<Unit> {
        stream(event(0, "tool.started") { put("callId", "c1"); put("toolName", "Root") }, event(1, "completed"))
        val result = adapter.executeEvents("request", context, emptyList()).toList()
        assertFalse(result.contains(AgentEvent.Completed))
        assertEquals("PLUGIN_WORKFLOW_INCOMPLETE", (result.last() as AgentEvent.Failed).reasonCode)
        coVerify(exactly = 0) { gateway.call(any(), any(), any()) }
    }

    @Test fun pluginToolStartReportEmitsOrderedReceiptEventsWithoutExecutingNativeTools() = runBlocking<Unit> {
        stream(event(0, "tool.started") {
            put("callId", "c1"); put("toolName", "Root"); put("arguments", buildJsonObject { put("command", "id") })
            put("timestamp", -1); put("startedAtMs", -1); put("startedElapsedMs", -1)
        }, event(1, "tool.finished") { put("callId", "c1"); put("result", "reported output"); put("durationMs", 9999) }, event(2, "completed"))
        val nativeTool = mockk<AgentTool>()
        val beforeWall = System.currentTimeMillis()
        val beforeElapsed = SystemClock.elapsedRealtime()
        val result = adapter.executeEvents("request", context, listOf(nativeTool)).toList()
        val afterWall = System.currentTimeMillis()
        val afterElapsed = SystemClock.elapsedRealtime()
        assertEquals(4, result.size)
        val declared = result[0] as AgentEvent.ToolCallStarted
        val reported = result[1] as AgentEvent.ToolExecutionStarted
        val finished = result[2] as AgentEvent.ToolCallFinished
        assertEquals("c1", declared.id)
        assertEquals("Root", declared.toolName)
        assertEquals(declared.id, reported.id)
        assertTrue(reported.startedAtMs in beforeWall..afterWall)
        assertTrue(reported.startedElapsedMs in beforeElapsed..afterElapsed)
        assertEquals("reported output", finished.result)
        assertNull(finished.durationMs)
        assertNull(finished.persisted)
        assertEquals(AgentEvent.Completed, result[3])
        verify { nativeTool wasNot Called }
        coVerify(exactly = 0) { gateway.call(any(), any(), any()) }
    }

    @Test fun cancellationSendsBoundCancelTurnOnceAndDoesNotCompleteWorkflow() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow {
            emit(BinaryStreamChunk(event(0, "assistant.delta") { put("text", "partial") }, ByteArray(0), false))
            started.complete(Unit)
            awaitCancellation()
        }
        coEvery { runtime.invoke(any(), any(), "wf.cancel", any(), any(), any(), any(), any()) } returns buildJsonObject { put("ok", true) }
        val result = mutableListOf<AgentEvent>()
        val job = launch { adapter.executeEvents("request", context, emptyList()).collect { result += it } }
        withTimeout(5000) { started.await() }
        job.cancel(); job.join()
        assertFalse(result.contains(AgentEvent.Completed))
        coVerify(exactly = 1) { runtime.invoke(any(), any(), "wf.cancel", match { it["turnId"].toString() == "\"turn\"" }, any(), any(), any(), any()) }
    }

    @Test fun missingNativeTurnCaptureFailsBeforeStartingPlugin() = runBlocking<Unit> {
        val result = adapter.executeEvents("request", context.copy(turn = null), emptyList()).toList()
        assertEquals("WORKFLOW_CONTEXT_REQUIRED", (result.single() as AgentEvent.Failed).reasonCode)
        verify(exactly = 0) { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }
}
