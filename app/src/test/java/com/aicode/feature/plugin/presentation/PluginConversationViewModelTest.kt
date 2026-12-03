package com.aicode.feature.plugin.presentation

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.aicode.R
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.session.PluginSessionMessage
import com.aicode.feature.plugin.domain.session.PluginSessionMutationResult
import com.aicode.feature.plugin.domain.session.PluginSessionPage
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import com.aicode.feature.plugin.runtime.PluginChatUiRequests
import com.aicode.feature.plugin.runtime.PluginConversationFixture
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginRemoteRunManager
import com.aicode.feature.plugin.runtime.PluginRemoteRunState
import com.aicode.feature.plugin.runtime.PluginSessionEventBus
import com.aicode.feature.plugin.runtime.PluginSessionHostService
import com.aicode.feature.plugin.runtime.PluginSessionRegistry
import com.aicode.feature.plugin.runtime.PluginSessionSourceService
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PluginConversationViewModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val registry = PluginSessionRegistry()
    private val events = PluginSessionEventBus()
    private val host = PluginSessionHostService(registry, events)
    private val service = mockk<PluginSessionSourceService>(relaxed = true)
    private val gateway = mockk<PluginHostGateway>()
    private val remote = mockk<PluginRemoteRunManager>(relaxed = true)
    private val workspaces = mockk<WorkspaceRepository>()
    private val selection = MutableStateFlow(WorkspaceRepository.Selection(null))
    private val store = ViewModelStore()
    private lateinit var fixture: PluginConversationFixture
    private lateinit var vm: PluginConversationViewModel
    private val sourceKey get() = fixture.capture.content.externalSessions.single().key
    private fun row(id: String = "first"): PluginSessionSummary = registry.groups.value.flatMap { it.sessions }.first { it.sessionId == id }
    private fun page(id: String = "first", message: String = "latest", hasMore: Boolean = false) = PluginSessionPage(
        id, id, "idle", listOf(PluginSessionMessage(message, "assistant", 1, "done", emptyList())), hasMore,
        if (hasMore) buildJsonObject { put("offset", 50) } else null
    )

    @Before fun setup() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        fixture = PluginConversationFixture(temporary.root)
        val manifest = PluginCoreFixtures.manifest(contributions = """
            "sessionSources":[{"id":"legacy","title":"Legacy","handlers":{"listSessions":"old.list","readSession":"old.read","sendMessage":"old.send","interruptSession":"old.stop","createSession":"old.create","refresh":"old.refresh"}}],
            "sessions":[{"id":"managed","title":"Managed","handlers":{"readMessages":"new.read","createSession":"new.create","deleteSession":"new.delete","renameSession":"new.rename","pinSession":"new.pin"}}]
        """.trimIndent(), runtime = """{"type":"python","entry":"module.py"}""")
        PluginCoreFixtures.install(fixture.manager, PluginCoreFixtures.archive(manifest, listOf("module.py" to ByteArray(0))))
        fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        host.replaceAll(fixture.context(), projection(1))
        every { workspaces.selection } returns selection
        every { remote.states } returns MutableStateFlow<Map<String, PluginRemoteRunState>>(emptyMap())
        coEvery { gateway.captureContext(any()) } answers { fixture.context() }
        coEvery { gateway.captureBackgroundContext(any(), any()) } answers { fixture.context(background = true) }
        coEvery { service.readSession(any(), any(), any(), any(), any()) } coAnswers { page(thirdArg()) }
        vm = PluginConversationViewModel(fixture.manager, gateway, service, registry, events, remote, workspaces, PluginChatUiRequests())
        vm.operationDispatcher = dispatcher
        store.put("external", vm)
        runCurrent()
    }

    @After fun cleanup() {
        store.clear()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    private fun projection(revision: Long, title: String = "First") = buildJsonObject {
        put("sourceId", "managed"); put("revision", revision)
        put("sessions", JsonArray(listOf("first", "second").map { id -> buildJsonObject { put("sessionId", id); put("title", if (id == "first") title else "Second") } }))
    }

    @Test fun managementMenuUsesOnlySupportedActions() {
        val summary = row().copy(managementCapabilities = setOf("rename", "delete"))
        assertEquals(setOf("rename"), pluginSessionMenuActions(summary, setOf("rename", "pin")))
        assertTrue(pluginSessionMenuActions(summary, emptySet()).isEmpty())
        assertEquals(setOf("delete", "pin"), pluginSessionMenuActions(summary.copy(managementCapabilities = emptySet()), setOf("delete", "pin")))
    }

    @Test fun rejectedDeletePreservesOpenPageDraftAndRegistryEntry() = runTest(dispatcher) {
        val selected = row()
        vm.select(selected); runCurrent()
        vm.updateDraft("keep my draft")
        val loaded = vm.state.value.page
        coEvery { service.deleteSession(any(), sourceKey, selected.sessionId) } returns PluginSessionMutationResult.Rejected("REMOTE_BUSY")
        vm.deleteSession(selected); runCurrent()
        assertEquals(selected.id, vm.state.value.selected?.id)
        assertSame(loaded, vm.state.value.page)
        assertEquals("keep my draft", vm.state.value.draft)
        assertEquals(selected, row())
        assertEquals("REMOTE_BUSY", vm.state.value.problem?.code)
        assertEquals(R.string.plugin_session_mutation_failed, vm.state.value.problem?.messageRes)
        coVerify(exactly = 0) { service.unfollowSession(any(), any(), any()) }
    }

    @Test fun failedRenameDoesNotOptimisticallyChangeTitleOrClose() = runTest(dispatcher) {
        vm.select(row()); runCurrent()
        coEvery { service.renameSession(any(), any(), any(), any()) } throws IllegalStateException("offline")
        vm.renameSession(row(), "New title"); runCurrent()
        assertEquals("First", vm.state.value.selected?.title)
        assertNotNull(vm.state.value.page)
        assertFalse(vm.state.value.mutating)
        assertEquals(R.string.plugin_session_mutation_failed, vm.state.value.problem?.messageRes)
    }

    @Test fun selectingNewSessionsNeverSubscribesOrStartsAWorkflow() = runTest(dispatcher) {
        vm.select(row().copy(workflowId = "test.sample:workflow", providerId = "provider", executionMode = "remote")); runCurrent()
        coVerify(exactly = 0) { remote.start(any(), any(), any(), any()) }
        coVerify(exactly = 0) { service.followSession(any(), any(), any()) }
        assertNotNull(vm.state.value.page)
    }

    @Test fun selectingLegacyRemoteSessionPreservesReadOnlySubscription() = runTest(dispatcher) {
        val context = fixture.context()
        host.setSessions(context, buildJsonObject {
            put("sourceId", "legacy"); put("sessions", JsonArray(listOf(buildJsonObject {
                put("sessionId", "legacy-session"); put("providerId", "provider"); put("executionMode", "remote")
            })))
        })
        val legacy = registry.groups.value.flatMap { it.sessions }.first { it.sessionId == "legacy-session" }
        vm.select(legacy); runCurrent()
        coVerify(exactly = 1) { service.followSession(any(), legacy.sourceKey, legacy.sessionId) }
        coVerify(exactly = 1) { remote.start(any(), legacy, null, any()) }
    }

    @Test fun lateOlderPageCannotReplaceNewLiveSnapshot() = runTest(dispatcher) {
        val older = CompletableDeferred<PluginSessionPage>()
        val first = page(hasMore = true)
        coEvery { service.readSession(any(), sourceKey, "first", null, any()) } returns first
        coEvery { service.readSession(any(), sourceKey, "first", first.nextCursor, any()) } coAnswers { older.await() }
        vm.select(row()); runCurrent()
        vm.loadMore(); runCurrent()
        events.publish(fixture.context(background = true), row().id, buildJsonObject {
            put("type", "snapshot"); put("page", buildJsonObject {
                put("sessionId", "first"); put("messages", JsonArray(listOf(buildJsonObject {
                    put("id", "new-live"); put("role", "assistant"); put("blocks", JsonArray(emptyList()))
                })))
            })
        })
        runCurrent()
        older.complete(page(message = "stale-older")); runCurrent()
        assertEquals(listOf("new-live"), vm.state.value.page?.messages?.map { it.id })
        assertFalse(vm.state.value.loadingMore)
    }

    @Test fun olderPageCannotCrossSessionSelectionOrSourceRevision() = runTest(dispatcher) {
        val older = CompletableDeferred<PluginSessionPage>()
        val first = page(hasMore = true)
        coEvery { service.readSession(any(), sourceKey, "first", null, any()) } returns first
        coEvery { service.readSession(any(), sourceKey, "first", first.nextCursor, any()) } coAnswers { older.await() }
        vm.select(row()); runCurrent()
        vm.loadMore(); runCurrent()
        vm.select(row("second")); runCurrent()
        older.complete(page(message = "stale-first")); runCurrent()
        assertEquals("second", vm.state.value.page?.sessionId)
        assertEquals(listOf("latest"), vm.state.value.page?.messages?.map { it.id })
    }

    @Test fun sourceRevisionRejectsAnOutstandingHistoryPage() = runTest(dispatcher) {
        val older = CompletableDeferred<PluginSessionPage>()
        val first = page(hasMore = true)
        coEvery { service.readSession(any(), sourceKey, "first", null, any()) } returns first
        coEvery { service.readSession(any(), sourceKey, "first", first.nextCursor, any()) } coAnswers { older.await() }
        vm.select(row()); runCurrent()
        vm.loadMore(); runCurrent()
        host.replaceAll(fixture.context(), projection(2, "New projection")); runCurrent()
        older.complete(page(message = "stale-source")); runCurrent()
        assertSame(first, vm.state.value.page)
        assertEquals("New projection", vm.state.value.selected?.title)
        assertEquals("SESSION_PAGE_CHANGED", vm.state.value.problem?.code)
    }

    @Test fun activationChangeCannotApplyAnOutstandingPage() = runTest(dispatcher) {
        val loaded = CompletableDeferred<PluginSessionPage>()
        coEvery { service.readSession(any(), any(), any(), any(), any()) } coAnswers { loaded.await() }
        vm.select(row()); runCurrent()
        fixture.current = false
        loaded.complete(page(message = "revoked")); runCurrent()
        assertNull(vm.state.value.page)
        assertEquals(R.string.plugin_session_operation_failed, vm.state.value.problem?.messageRes)
    }

    @Test fun liveAndHistoricalToolIdsUseTheSameCallIdentity() = runTest(dispatcher) {
        vm.select(row()); runCurrent()
        events.publish(fixture.context(background = true), row().id, buildJsonObject {
            put("type", "tool-start"); put("callId", "call-one"); put("name", "readFile")
        })
        runCurrent()
        assertEquals(setOf("tool_call-one"), vm.state.value.tools.keys)
        events.publish(fixture.context(background = true), row().id, buildJsonObject {
            put("type", "message"); put("message", buildJsonObject {
                put("id", "tool_call-one"); put("role", "tool"); put("blocks", JsonArray(emptyList()))
            })
        })
        runCurrent()
        assertTrue(vm.state.value.tools.isEmpty())
        assertTrue(vm.state.value.page!!.messages.any { it.id == "tool_call-one" })
    }
}
