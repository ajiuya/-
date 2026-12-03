package com.aicode.feature.plugin.runtime

import android.app.Application
import com.aicode.feature.agent.domain.workflow.SessionRef
import com.aicode.feature.agent.domain.workflow.TurnPersistence
import com.aicode.feature.agent.domain.workflow.WorkflowTurnContext
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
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
class PluginWorkflowEventBusTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var fixture: PluginConversationFixture
    private val bus = PluginWorkflowEventBus()

    @Before fun setup() = runBlocking<Unit> { fixture = PluginConversationFixture(temporary.root); fixture.install() }

    private fun turn(context: PluginInvocationContext, id: String = "turn", external: Boolean = false) = WorkflowTurnContext(
        id, if (external) SessionRef.External(fixture.capture.id, "opaque", "${fixture.capture.id}:history") else SessionRef.Room("chat-A"),
        "provider", "model", null, mockk<TurnPersistence>(relaxed = true), pluginContext = context,
        targetBackendCapture = mockk(relaxed = true), checkCurrent = { context.checkCurrent() })

    private fun event(sequence: Long = 0, type: String = "assistant.delta", session: String = "chat-A", source: String? = null): JsonObject =
        buildJsonObject {
            put("turnId", "turn"); put("sessionId", session); put("sequence", sequence)
            source?.let { put("sourceKey", it) }
            put("event", buildJsonObject { put("type", type); put("text", "body") })
        }

    private suspend fun denied(code: String, block: suspend () -> Unit) {
        try { block(); fail("Expected $code") } catch (failure: PluginHostException) { assertEquals(code, failure.code) }
    }

    @Test fun exactInvocationOwnsEventsAndGenericSiblingCannotPublish() = runBlocking<Unit> {
        val context = fixture.context()
        val lease = bus.open(context, turn(context), "sample.plugin:workflow")
        val sibling = fixture.context()
        denied("WORKFLOW_FORBIDDEN") { bus.emit(sibling, event()) }
        bus.emit(context, event())
        assertEquals("assistant.delta", lease.events.receive()["type"].toString().trim('"'))
        bus.close(lease)
    }

    @Test fun duplicateSequenceAndWrongSessionOrSourceAreRejected() = runBlocking<Unit> {
        val context = fixture.context()
        val lease = bus.open(context, turn(context), "sample.plugin:workflow")
        bus.emit(context, event(sequence = 2))
        denied("WORKFLOW_EVENT_STALE") { bus.emit(context, event(sequence = 2)) }
        denied("WORKFLOW_EVENT_STALE") { bus.emit(context, event(sequence = 1)) }
        denied("WORKFLOW_FORBIDDEN") { bus.emit(context, event(sequence = 3, session = "chat-B")) }
        denied("WORKFLOW_FORBIDDEN") { bus.emit(context, event(sequence = 3, source = "other")) }
        bus.close(lease)
    }

    @Test fun terminalIsExplicitAndRejectsLateEvents() = runBlocking<Unit> {
        val context = fixture.context()
        val lease = bus.open(context, turn(context), "sample.plugin:workflow")
        assertFalse(lease.terminal)
        bus.emit(context, event(type = "failed"))
        assertTrue(lease.terminal)
        denied("WORKFLOW_TURN_FINISHED") { bus.emit(context, event(sequence = 1)) }
        bus.close(lease)
        denied("WORKFLOW_TURN_NOT_FOUND") { bus.emit(context, event(sequence = 2)) }
    }

    @Test fun closingOldLeaseCannotCloseNewOwnerWithSameTurnId() = runBlocking<Unit> {
        val firstContext = fixture.context()
        val first = bus.open(firstContext, turn(firstContext), "sample.plugin:workflow")
        bus.close(first)
        val secondContext = fixture.context()
        val second = bus.open(secondContext, turn(secondContext), "sample.plugin:workflow")
        bus.close(first)
        bus.emit(secondContext, event())
        assertFalse(second.closed)
        assertEquals("assistant.delta", second.events.receive()["type"].toString().trim('"'))
        bus.close(second)
    }

    @Test fun revokedSourceAndModeLikeEventsCannotCreateAuthority() = runBlocking<Unit> {
        val context = fixture.context()
        val lease = bus.open(context, turn(context), "sample.plugin:workflow")
        denied("PARAM_INVALID") { bus.emit(context, event(type = "modeChanged")) }
        fixture.current = false
        try { bus.emit(context, event()); fail("Revoked source must fail") } catch (_: CancellationException) { }
        bus.close(lease)
    }

    @Test fun externalSessionRequiresExactOwnerAndSourceKey() = runBlocking<Unit> {
        val context = fixture.context()
        val lease = bus.open(context, turn(context, external = true), "sample.plugin:workflow")
        denied("WORKFLOW_FORBIDDEN") { bus.emit(context, event(session = "opaque")) }
        bus.emit(context, event(session = "opaque", source = "${fixture.capture.id}:history"))
        assertFalse(lease.terminal)
        bus.close(lease)
    }
}
