package com.aicode.feature.plugin.runtime

import android.app.Application
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.session.PluginSessionMutationResult
import com.aicode.feature.plugin.domain.session.pluginSessionToolMessageId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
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
class PluginExternalSessionServiceTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var fixture: PluginConversationFixture
    private lateinit var context: PluginInvocationContext
    private val registry = PluginSessionRegistry()
    private val host = PluginSessionHostService(registry, PluginSessionEventBus())
    private val runtime = mockk<PluginRuntimeManager>()
    private val gateway = mockk<PluginHostGateway>()
    private lateinit var service: PluginSessionSourceService
    private fun source() = fixture.capture.content.externalSessions.single()

    @Before fun setup() = runBlocking<Unit> {
        fixture = PluginConversationFixture(temporary.root)
        val manifest = PluginCoreFixtures.manifest(contributions = """
            "sessionSources":[{"id":"legacy","title":"Legacy","handlers":{"listSessions":"old.list","readSession":"old.read","sendMessage":"old.send","interruptSession":"old.stop","createSession":"old.create","refresh":"old.refresh"}}],
            "sessions":[{"id":"managed","title":"Managed","handlers":{"readMessages":"new.read","refresh":"new.refresh","createSession":"new.create","deleteSession":"new.delete","renameSession":"new.rename","pinSession":"new.pin"}}]
        """.trimIndent(), runtime = """{"type":"python","entry":"module.py"}""")
        PluginCoreFixtures.install(fixture.manager, PluginCoreFixtures.archive(manifest, listOf("module.py" to ByteArray(0))))
        fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        context = fixture.context()
        coEvery { gateway.authorize(any(), any(), any(), any(), any(), any()) } returns Unit
        coEvery { gateway.captureBackgroundContext(any(), any()) } answers { fixture.context(background = true) }
        service = PluginSessionSourceService(fixture.manager, runtime, registry, fixture.capabilities, Provider { gateway })
        host.replaceAll(context, projection(1, "s1"))
    }

    private fun projection(revision: Long, id: String = "s1", title: String = "Original") = buildJsonObject {
        put("sourceId", "managed"); put("revision", revision)
        put("sessions", JsonArray(listOf(buildJsonObject { put("sessionId", id); put("title", title) })))
    }
    private fun row() = registry.requireSession(context, source().key, "s1")
    private fun respond(handler: String, result: JsonObject) {
        coEvery { runtime.invoke(any(), any(), handler, any(), any(), any(), "sessions.invoke", any()) } returns result
    }
    private fun denied(code: String, block: () -> Any?) {
        try { block(); fail("Expected $code") } catch (failure: PluginHostException) { assertEquals(code, failure.code) }
    }

    @Test fun oldSixCallbacksAndNewManagementProjectionCoexist() {
        host.setSessions(context, buildJsonObject {
            put("sourceId", "legacy"); put("sessions", JsonArray(listOf(buildJsonObject { put("sessionId", "old") })))
        })
        assertEquals(2, registry.groups.value.single().sessions.size)
        assertEquals(setOf("create", "delete", "rename", "pin"), row().managementCapabilities)
        assertNotNull(fixture.capture.content.sessionSources.single().handlers.interruptSession)
        assertEquals("old.refresh", fixture.capture.content.sessionSources.single().handlers.refresh)
    }

    @Test fun duplicateAndLateRevisionCannotReplaceCurrentProjection() {
        host.upsert(context, projection(2, title = "New"))
        denied("SESSION_EVENT_STALE") { host.replaceAll(context, projection(1, title = "Old")) }
        denied("SESSION_EVENT_STALE") { host.upsert(context, projection(2, title = "Duplicate")) }
        assertEquals("New", row().title)
    }

    @Test fun sourceReplacementInvalidatesOldTicket() {
        val ticket = registry.ticket(context, source().key)
        host.upsert(context, projection(2, title = "Updated"))
        denied("SESSION_SOURCE_CHANGED") { registry.checkTicket(context, source().key, ticket) }
    }

    @Test fun rejectedDeleteDoesNotRemoveSessionAndDoesRequireNativeAuthorization() = runBlocking<Unit> {
        respond("new.delete", buildJsonObject { put("ok", false); put("code", "REMOTE_BUSY") })
        val result = service.deleteSession(context, source().key, "s1")
        assertEquals(PluginSessionMutationResult.Rejected("REMOTE_BUSY"), result)
        assertEquals("Original", row().title)
        coVerify(exactly = 1) { gateway.authorize(context, "sessions.delete", any(), PluginApprovalOperation.EXECUTE_TOOL, any(), any()) }
    }

    @Test fun missingBusinessResultCannotBeTreatedAsSuccessfulDelete() = runBlocking<Unit> {
        respond("new.delete", buildJsonObject { put("accepted", true) })
        try { service.deleteSession(context, source().key, "s1"); fail("Explicit result required") }
        catch (failure: PluginHostException) { assertEquals("SESSION_SOURCE_INVALID", failure.code) }
        assertEquals("Original", row().title)
    }

    @Test fun confirmedRenamePinAndDeleteUpdateProjectionAfterResponse() = runBlocking<Unit> {
        respond("new.rename", buildJsonObject { put("ok", true) })
        assertTrue(service.renameSession(context, source().key, "s1", "Renamed") is PluginSessionMutationResult.Success)
        assertEquals("Renamed", row().title)
        respond("new.pin", buildJsonObject { put("ok", true) })
        assertTrue(service.pinSession(context, source().key, "s1", true) is PluginSessionMutationResult.Success)
        assertTrue(row().isPinned)
        respond("new.delete", buildJsonObject { put("ok", true) })
        assertTrue(service.deleteSession(context, source().key, "s1") is PluginSessionMutationResult.Success)
        assertTrue(registry.groups.value.single().sessions.isEmpty())
    }

    @Test fun mutationResponseCannotOverwriteConcurrentPush() = runBlocking<Unit> {
        coEvery { runtime.invoke(any(), any(), "new.rename", any(), any(), any(), "sessions.invoke", any()) } coAnswers {
            host.upsert(context, projection(2, title = "Concurrent"))
            buildJsonObject { put("ok", true) }
        }
        try { service.renameSession(context, source().key, "s1", "Late"); fail("Old response must be stale") }
        catch (failure: PluginHostException) { assertEquals("SESSION_SOURCE_CHANGED", failure.code) }
        assertEquals("Concurrent", row().title)
    }

    @Test fun opaqueObjectCursorIsPassedWithoutStringConversion() = runBlocking<Unit> {
        val cursor = buildJsonObject { put("offset", 20); put("token", JsonArray(listOf(JsonPrimitive(1)))) }
        respond("new.read", buildJsonObject { put("sessionId", "s1"); put("messages", JsonArray(emptyList())); put("nextCursor", cursor); put("hasMore", true) })
        val page = service.readSession(context, source().key, "s1", cursor)
        assertEquals(cursor, page.nextCursor)
        coVerify { runtime.invoke(any(), any(), "new.read", match { it["cursor"] == cursor }, any(), any(), "sessions.invoke", any()) }
    }

    @Test fun createdSessionRequiresExplicitSuccessAndReturnedSummary() = runBlocking<Unit> {
        respond("new.create", buildJsonObject { put("ok", true); put("session", buildJsonObject { put("sessionId", "created"); put("title", "Created") }) })
        val result = service.createManagedSession(context, source().key, buildJsonObject { put("title", "Created") })
        assertEquals("created", (result as PluginSessionMutationResult.Success).summary?.sessionId)
        assertEquals(2, registry.groups.value.single().sessions.size)
    }

    @Test fun toolIdentityMatchesNativeLiveToolMessageConvention() {
        val message = PluginSessionCodec.message(buildJsonObject {
            put("id", "m1"); put("role", "assistant"); put("blocks", JsonArray(listOf(buildJsonObject {
                put("type", "tool"); put("id", "call-1"); put("name", "readFile"); put("arguments", buildJsonObject { put("path", "a.kt") }); put("result", "output")
            })))
        })
        val tool = message.blocks.single() as com.aicode.feature.plugin.domain.session.PluginMessageBlock.Tool
        assertEquals("tool_call-1", pluginSessionToolMessageId(requireNotNull(tool.callId)))
        assertEquals("output", tool.output)
    }
}
