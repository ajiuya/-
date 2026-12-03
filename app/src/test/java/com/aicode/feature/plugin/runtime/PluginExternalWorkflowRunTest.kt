package com.aicode.feature.plugin.runtime

import android.app.Application
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.domain.workflow.AgentWorkflow
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.domain.workflow.SessionRef
import com.aicode.feature.agent.domain.workflow.WorkflowDescriptor
import com.aicode.feature.agent.domain.workflow.WorkflowNotFoundException
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.After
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
class PluginExternalWorkflowRunTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var fixture: PluginConversationFixture
    private lateinit var workflowCapture: PluginCapture
    private lateinit var sourceContext: PluginInvocationContext
    private lateinit var workflowContext: PluginInvocationContext
    private lateinit var session: PluginSessionSummary
    private lateinit var manager: PluginRemoteRunManager
    private val execution = mockk<WorkspaceExecutionContext>(relaxed = true)
    private val gateway = mockk<PluginHostGateway>()
    private val registry = PluginSessionRegistry()
    private val workflows = AgentWorkflowRegistry()
    private val workflow = mockk<AgentWorkflow>()

    @Before fun setup() = runBlocking<Unit> {
        fixture = PluginConversationFixture(temporary.root)
        val sourceManifest = PluginCoreFixtures.manifest(contributions = """
            "sessions":[{"id":"source","title":"Source","handlers":{"readMessages":"sessions.read"}}]
        """.trimIndent(), runtime = """{"type":"python","entry":"module.py"}""")
        PluginCoreFixtures.install(fixture.manager, PluginCoreFixtures.archive(sourceManifest, listOf("module.py" to ByteArray(0))))
        fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        val workflowManifest = PluginCoreFixtures.manifest(contributions = """
            "workflows":[{"id":"flow","title":"Flow","handlers":{"startTurn":"start","cancelTurn":"cancel"}}]
        """.trimIndent(), runtime = """{"type":"python","entry":"module.py"}""", id = "other.plugin")
        PluginCoreFixtures.install(fixture.manager, PluginCoreFixtures.archive(workflowManifest, listOf("module.py" to ByteArray(0))))
        workflowCapture = PluginCoreFixtures.activate(fixture.manager, "other.plugin")
        sourceContext = fixture.context(execution = execution)
        val host = PluginSessionHostService(registry, PluginSessionEventBus())
        host.replaceAll(sourceContext, buildJsonObject {
            put("sourceId", "source"); put("revision", 1)
            put("sessions", JsonArray(listOf(buildJsonObject { put("sessionId", "opaque"); put("workflowId", "other.plugin:flow") })))
        })
        session = registry.groups.value.single().sessions.single()
        val directory = fixture.manager.dataDirectory(workflowCapture.id).apply { mkdirs() }
        workflowContext = PluginInvocationContext(workflowCapture, execution, "/work", session.id, directory,
            fixture.changes, sourceIdentity = Any(), runtimeOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "workflow-test")) {
            sourceContext.checkCurrent()
        }
        coEvery { gateway.captureContext(any(), any(), any(), any()) } returns workflowContext
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } returns Unit
        workflows.syncPluginWorkflows("other.plugin", listOf(WorkflowDescriptor("other.plugin:flow", "Flow", "other.plugin") to workflow), Any()) {
            workflowCapture.checkActive()
        }
        manager = PluginRemoteRunManager(mockk(), mockk(), registry, Provider { gateway }, fixture.manager, workflows)
    }

    @After fun close() { if (::manager.isInitialized) manager.close() }

    @Test fun openingExternalSessionNeverStartsItsWorkflow() = runBlocking<Unit> {
        manager.start(sourceContext, session, null)
        verify(exactly = 0) { workflow.executeEvents(any(), any(), any()) }
        coVerify(exactly = 0) { gateway.authorize(any(), any(), any(), any(), any(), any()) }
        assertTrue(manager.states.value.isEmpty())
    }

    @Test fun explicitSendBindsSourceAndWorkflowPluginSeparatelyAndUsesProjectionOnly() = runBlocking<Unit> {
        val captured = slot<AgentContext>()
        val finished = CompletableDeferred<Unit>()
        every { workflow.executeEvents("request", capture(captured), any()) } returns flow {
            emit(AgentEvent.AssistantDelta("Hello"))
            requireNotNull(captured.captured.turn).persistence.persistWorkflowState("new-state")
            emit(AgentEvent.AssistantText("Hello", messageId = "m1"))
            emit(AgentEvent.Completed)
        }
        manager.start(sourceContext, session, "request") { finished.complete(Unit) }
        withTimeout(5000) { finished.await() }
        val turn = requireNotNull(captured.captured.turn)
        assertEquals(SessionRef.External("sample.plugin", "opaque", session.sourceKey), turn.sessionRef)
        assertSame(workflowContext, turn.pluginContext)
        assertEquals("other.plugin", turn.pluginContext?.capture?.id)
        assertEquals("new-state", registry.requireSession(sourceContext, session.sourceKey, session.sessionId).workflowState)
        assertEquals("Hello", manager.states.value[session.id]?.settled?.last()?.content)
        coVerify(exactly = 1) { gateway.authorize(sourceContext, "sessions.workflowSend", any(), any(), any(), any()) }
        coVerify(exactly = 1) { gateway.authorize(workflowContext, "workflow.startTurn", any(), any(), any(), any()) }
    }

    @Test fun pluginToolReportsProjectExternalMessagesWithoutProvidingNativeTools() = runBlocking<Unit> {
        val suppliedTools = slot<List<AgentTool>>()
        val refreshed = CompletableDeferred<Unit>()
        every { workflow.executeEvents("tool request", any(), capture(suppliedTools)) } returns flow {
            emit(AgentEvent.ToolCallStarted("c1", "Root", "{\"command\":\"id\"}"))
            emit(AgentEvent.ToolExecutionStarted("c1", System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()))
            emit(AgentEvent.ToolCallProgress("c1", "Root", "reported output"))
            emit(AgentEvent.ToolCallFinished("c1", "Root", "reported output", false))
            emit(AgentEvent.Completed)
        }
        manager.start(sourceContext, session, "tool request") { refreshed.complete(Unit) }
        withTimeout(5000) { refreshed.await() }
        assertTrue(suppliedTools.captured.isEmpty())
        val tool = manager.states.value[session.id]?.settled?.single { it.role == com.aicode.feature.agent.presentation.MessageRole.TOOL }
        assertNotNull(tool)
        assertEquals("tool_c1", tool?.id)
        assertEquals("Root", tool?.toolName)
        assertEquals("reported output", tool?.content)
        assertTrue(manager.states.value[session.id]?.tools.isNullOrEmpty())
        coVerify(exactly = 0) { gateway.call(any(), any(), any()) }
    }

    @Test fun explicitMissingWorkflowDoesNotFallBackToBuiltinOrProvider() = runBlocking<Unit> {
        workflows.unregisterPlugin("other.plugin", Any())
        val missing = session.copy(workflowId = "other.plugin:missing")
        val ticket = registry.ticket(sourceContext, session.sourceKey)
        registry.updateSessions(sourceContext, session.sourceKey, ticket) { listOf(missing) }
        try { manager.start(sourceContext, missing, "request"); fail("Missing workflow must fail") }
        catch (failure: WorkflowNotFoundException) { assertEquals("other.plugin:missing", failure.workflowId) }
        verify(exactly = 0) { workflow.executeEvents(any(), any(), any()) }
    }

    @Test fun failureNeverCallsSuccessRefreshOrAcknowledgesPersistence() = runBlocking<Unit> {
        var refreshed = false
        every { workflow.executeEvents(any(), any(), any()) } returns flow { emit(AgentEvent.Failed("failed", "REMOTE_FAILED")) }
        manager.start(sourceContext, session, "request") { refreshed = true }
        withTimeout(5000) { manager.states.first { it[session.id]?.error != null && it[session.id]?.running == false } }
        assertFalse(refreshed)
        assertEquals("REMOTE_FAILED", manager.states.value[session.id]?.error)
    }
}
