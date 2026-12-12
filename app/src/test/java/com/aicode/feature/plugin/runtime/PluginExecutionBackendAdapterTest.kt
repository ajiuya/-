package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.CommandEvent
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.terminal.domain.TerminalResourceOwner
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginExecutionBackendCapabilitiesRef
import com.aicode.feature.plugin.domain.PluginExecutionBackendDefinition
import com.aicode.feature.plugin.domain.PluginExecutionBackendHandlersRef
import com.aicode.feature.plugin.domain.PluginRuntime
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.aicode.feature.workspace.domain.FileReadTooLargeException
import com.aicode.feature.workspace.domain.sha256Fingerprint
import com.aicode.feature.workspace.domain.model.WorkspaceType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.File
import java.util.Base64
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class PluginExecutionBackendAdapterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val capture = mockk<PluginCapture>(relaxed = true) {
        every { id } returns "sample.plugin"
        every { installRevision } returns "installation"
        every { contentHash } returns "content"
        every { activationEpoch } returns 4L
    }
    private val pluginRuntime = PluginRuntime("sample.plugin", "javascript", File("/plugin"), File("/plugin/main.js"), listOf("node", "main.js"))
    private val definition = PluginExecutionBackendDefinition("sample.plugin", "remote", LocalizedText.single("Remote"), LocalizedText.single(""),
        PluginExecutionBackendCapabilitiesRef(), PluginExecutionBackendHandlersRef(fs = "fs", exec = "exec", execStream = "stream", workspaceList = "list"), pluginRuntime, "1.0.0")
    private val runtime = mockk<PluginRuntimeManager>()
    private val gateway = mockk<PluginHostGateway>(relaxed = true)
    private val ref = WorkspaceRef.plugin("sample.plugin", "remote", "workspace")
    private var active = true
    private val adapter = PluginExecutionBackendAdapter(definition, capture, runtime, Provider { gateway }, {
        if (!active) throw CancellationException("publication revoked")
    })

    private data class Review(val endpoints: List<Pair<String, JsonObject>>, val operation: PluginApprovalOperation,
        val details: JsonObject, val session: JsonObject?) {
        val paths get() = endpoints.map { (name, args) -> name to args.getValue("path").jsonPrimitive.content }
    }

    private fun reviews(onReview: (Review) -> Unit = {}): List<Review> {
        val reviews = mutableListOf<Review>()
        coEvery { gateway.authorizeOperations(any(), any(), any(), any(), matchNullable { true }) } answers {
            val review = Review(arg(1), arg(2), Json.parseToJsonElement(arg<String>(3)).jsonObject, arg(4))
            reviews += review
            onReview(review)
        }
        return reviews
    }

    private fun context(workspace: WorkspaceRef = ref): PluginInvocationContext {
        val context = spyk(PluginInvocationContext(capture, null, "/logical/workspace", "session", temporary.newFolder(),
            MutableSharedFlow(), sourceIdentity = Any(), workspaceRef = workspace, sourceCheck = {}))
        every { context.runtimeContext() } returns mockk(relaxed = true)
        return context
    }

    @Test fun publishedMetadataHasNoExecutableProviderUntilAnExactContextIsBound() {
        assertThrows(PluginHostException::class.java) { adapter.commandEngine }
        assertThrows(PluginHostException::class.java) { adapter.fileAccess }
        val context = context()
        assertNotNull(adapter.bind(context, ref).commandEngine)
        every { context.workspaceRef } returns WorkspaceRef.plugin("sample.plugin", "remote", "another")
        assertThrows(PluginHostException::class.java) { adapter.bind(context, ref) }
    }

    @Test fun commandReviewsMatchTheDispatchedHandlerWorkspaceAndExactArguments() = runBlocking<Unit> {
        val reviews = reviews()
        fun checkDispatch(mode: String, handler: String, args: JsonObject, timeoutMs: Long) {
            val review = reviews.last()
            assertEquals(PluginApprovalOperation.EXECUTE_COMMAND, review.operation)
            assertEquals(listOf("Bash" to args), review.endpoints)
            assertEquals(buildJsonObject { put("dispatch", mode); put("handler", handler); put("args", args) }, review.details)
            val session = requireNotNull(review.session)
            assertEquals(review.details, session["request"])
            assertEquals(JsonPrimitive("/logical/workspace"), session["workspacePath"])
            assertEquals(JsonPrimitive(timeoutMs), args["timeoutMs"])
        }
        coEvery { runtime.invoke(any(), any(), any(), any(), any(), any(), "backend.invoke", any()) } answers {
            checkDispatch("sync", arg(2), arg(3), arg(7)); buildJsonObject { put("exitCode", 0) }
        }
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), "backend.invoke", any(), any()) } answers {
            checkDispatch("stream", arg(2), arg(3), arg(7)); flowOf(BinaryStreamChunk(ended = true))
        }
        val engine = adapter.bind(context(), ref).commandEngine
        engine.runCommandSync("pwd", "/one", 1001)
        engine.runCommandSyncWithExit("pwd", "/one", 1001)
        engine.runCommandSync("pwd", "/two", 1001)
        engine.runCommandSync("pwd", "/one", 1002)
        engine.runCommandSyncUnbounded("pwd", "/one", 1001)
        engine.runCommandSync("pwd", null, 1001)
        engine.runCommandSync("pwd", "", 1001)
        val other = ref.copy(workspaceId = "another")
        adapter.bind(context(other), other).commandEngine.runCommandSync("pwd", "/one", 1001)
        val sameHandler = PluginExecutionBackendAdapter(definition.copy(handlers = definition.handlers.copy(execStream = "exec")),
            capture, runtime, Provider { gateway }, {}).bind(context(), ref).commandEngine
        sameHandler.runCommandStream("pwd", "/one", 1001).toList()
        engine.runCommandStream("pwd", "/one", 1001).toList()

        assertEquals(10, reviews.size)
        val base = buildJsonObject {
            put("command", "pwd"); put("projectPath", "/one"); put("timeoutMs", 1001); put("unbounded", false)
            put("backendId", definition.key); put("workspaceId", ref.workspaceId)
        }
        assertEquals(listOf(base, base, JsonObject(base + ("projectPath" to JsonPrimitive("/two"))),
            JsonObject(base + ("timeoutMs" to JsonPrimitive(1002))), JsonObject(base + ("unbounded" to JsonPrimitive(true))),
            JsonObject(base - "projectPath"), JsonObject(base + ("projectPath" to JsonPrimitive(""))),
            JsonObject(base + ("workspaceId" to JsonPrimitive("another"))), base, base), reviews.map { it.details["args"] })
        assertEquals(reviews[0].session, reviews[1].session)
        assertEquals(9, reviews.map { it.session }.distinct().size)
    }

    @Test fun missingCommandExitRemainsUnknownAndNeverInvokesTheSyncCommand() = runBlocking<Unit> {
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(
            BinaryStreamChunk(buildJsonObject { put("text", "output") }),
            BinaryStreamChunk(buildJsonObject { put("ok", true) }, ended = true))
        val events = adapter.bind(context(), ref).commandEngine.runCommandStream("command").toList()
        assertEquals(listOf(CommandEvent.Line("output"), CommandEvent.Exit(null)), events)
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun commandPayloadKeepsUtf8AndLineBoundariesAcrossFrames() = runBlocking<Unit> {
        val text = "汉字\r\nlast".toByteArray()
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(
            BinaryStreamChunk(payload = text.copyOfRange(0, 2)),
            BinaryStreamChunk(payload = text.copyOfRange(2, 5)),
            BinaryStreamChunk(payload = text.copyOfRange(5, text.size)),
            BinaryStreamChunk(buildJsonObject { put("type", "exit"); put("exitCode", 12) }, ended = true))
        assertEquals(listOf(CommandEvent.Line("汉字"), CommandEvent.Line("last"), CommandEvent.Exit(12)),
            adapter.bind(context(), ref).commandEngine.runCommandStream("command").toList())
    }

    @Test fun deliveredOutputThenDisconnectNeverReplaysTheCommand() = runBlocking<Unit> {
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow {
            emit(BinaryStreamChunk(buildJsonObject { put("text", "already executed") }))
            throw PluginProcessException("PLUGIN_EXITED", "closed")
        }
        val events = mutableListOf<CommandEvent>()
        val error = runCatching { adapter.bind(context(), ref).commandEngine.runCommandStream("mutation").collect { events += it } }.exceptionOrNull()
        assertTrue(error is PluginProcessException)
        assertEquals(listOf(CommandEvent.Line("already executed")), events)
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun aLocalUnsentProofAllowsOneFiniteJsonCallButRemoteErrorCodesDoNot() = runBlocking<Unit> {
        val reviews = reviews()
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow { throw PluginRequestNotSentException() }
        coEvery { runtime.invoke(any(), any(), "exec", any(), any(), any(), "backend.invoke", any()) } returns buildJsonObject {
            put("output", "fallback"); put("exitCode", 9)
        }
        val events = adapter.bind(context(), ref).commandEngine.runCommandStream("command").toList()
        assertEquals(listOf(CommandEvent.Line("fallback"), CommandEvent.Exit(9)), events)
        assertEquals(listOf("stream" to "stream", "sync" to "exec"), reviews.map {
            it.details.getValue("dispatch").jsonPrimitive.content to it.details.getValue("handler").jsonPrimitive.content
        })
        assertNotEquals(reviews.first().session, reviews.last().session)
        coVerify(exactly = 1) { runtime.invoke(any(), any(), "exec", any(), any(), any(), "backend.invoke", any()) }
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow {
            throw PluginProcessException("PLUGIN_IPC_UNAVAILABLE", "peer forged error")
        }
        assertTrue(runCatching { adapter.bind(context(), ref).commandEngine.runCommandStream("different").toList() }.exceptionOrNull() is PluginProcessException)
        coVerify(exactly = 1) { runtime.invoke(any(), any(), "exec", any(), any(), any(), "backend.invoke", any()) }
    }

    @Test fun replacingPublicationInvalidatesBoundViewsBeforeAnyHandlerCall() = runBlocking<Unit> {
        val bound = adapter.bind(context(), ref)
        active = false
        assertThrows(CancellationException::class.java) { bound.fileAccess.exists("/logical/file") }
        assertTrue(runCatching { bound.commandEngine.runCommandSyncWithExit("must not execute") }.exceptionOrNull() is CancellationException)
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun delegatedPluginOwnerIsKeptSeparateFromBackendProviderAndUnknownCleanupKeepsItsHandle() = runBlocking<Unit> {
        val reviews = reviews()
        val terminalAdapter = PluginExecutionBackendAdapter(definition.copy(
            capabilities = definition.capabilities.copy(terminal = true), handlers = definition.handlers.copy(terminal = "terminal")),
            capture, runtime, Provider { gateway }, {})
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(BinaryStreamChunk(ended = true))
        coEvery { runtime.invoke(any(), any(), "terminal", any(), any(), any(), "backend.invoke", any()) } answers {
            val values = arg<JsonObject>(3)
            when ((values["op"] as JsonPrimitive).content) {
                "start" -> buildJsonObject { put("tabId", "raw-tab") }
                "status" -> buildJsonObject { put("running", false); put("taskStatus", "UNKNOWN"); put("cleanupStatus", "UNKNOWN") }
                "close" -> buildJsonObject { put("ok", true); put("cleanupStatus", "UNKNOWN") }
                else -> error("Unexpected terminal operation")
            }
        }
        val provider = terminalAdapter.bind(context(), ref).terminalSessionProvider!!
        val caller = TerminalResourceOwner("caller.plugin", "resource")
        val id = provider.startPluginCommand("command", null, caller) {}
        assertNull(reviews.single().session)
        assertEquals(JsonPrimitive("start"), reviews.single().endpoints.single().second["action"])
        assertNull(provider.pluginTabStatus(id, TerminalResourceOwner(caller.pluginId, "other")))
        assertFalse(provider.writePluginInput(id, TerminalResourceOwner("another.plugin", caller.resourceId), "bad", true))
        assertTrue(provider.listTabs().isEmpty())
        assertEquals(false, provider.pluginTabStatus(id, caller)?.exitKnown)
        assertFalse(provider.closePluginTab(id, caller))
        assertNotNull(provider.pluginTabStatus(id, caller))
        coVerify(exactly = 0) { runtime.invoke(any(), any(), "terminal", match { it["op"] == JsonPrimitive("send") }, any(), any(), any(), any()) }
    }

    @Test fun terminalReviewsUseTheHostHandleEvenWhenTheBackendRepeatsATabId() = runBlocking<Unit> {
        val reviews = reviews()
        val terminalAdapter = PluginExecutionBackendAdapter(definition.copy(
            capabilities = definition.capabilities.copy(terminal = true), handlers = definition.handlers.copy(terminal = "terminal")),
            capture, runtime, Provider { gateway }, {})
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(BinaryStreamChunk(ended = true))
        coEvery { runtime.invoke(any(), any(), "terminal", any(), any(), any(), "backend.invoke", any()) } answers {
            if (arg<JsonObject>(3)["op"] == JsonPrimitive("start")) buildJsonObject { put("tabId", "same-remote-id") }
            else buildJsonObject { put("ok", true) }
        }
        coEvery { runtime.invokeBinary(any(), any(), "terminal", any(), any(), any(), "backend.invoke", any(), any()) } returns
            BinaryResult(buildJsonObject { put("ok", true) })
        val provider = terminalAdapter.bind(context(), ref).terminalSessionProvider!!
        val first = provider.startBackgroundCommand("pwd", sourceSessionId = "session")
        val second = provider.startOwnedBackgroundCommand("pwd", null, false, RuntimeOwner(RuntimeOwnerKind.AGENT, "session"))
        assertEquals(reviews[0].details, reviews[1].details)
        assertNotEquals(requireNotNull(reviews[0].session), requireNotNull(reviews[1].session))
        assertTrue(provider.sendInput(first, "pwd"))
        assertTrue(provider.sendInput(second, "pwd"))
        assertEquals(reviews[2].endpoints, reviews[3].endpoints)
        assertEquals(JsonPrimitive(first), requireNotNull(reviews[2].session)["target"])
        assertEquals(JsonPrimitive(second), requireNotNull(reviews[3].session)["target"])
        assertNotEquals(reviews[2].session, reviews[3].session)
        assertTrue(provider.writeBytesToTab(first, 1, 2))
        assertTrue(provider.writeBytesToTab(first, 2, 1))
        assertEquals(reviews[4].details, reviews[5].details)
        assertFalse(reviews[4].details.toString().contains("AQI="))
        assertEquals(JsonPrimitive(2), reviews[4].details["bytes"])
        assertNotEquals(requireNotNull(reviews[4].session), requireNotNull(reviews[5].session))
        assertEquals(6, reviews.size)
    }

    @Test fun terminalCloseRequiresExplicitVerifiedCleanupAndAcknowledgementBeforeRemovingItsHandle() = runBlocking<Unit> {
        val terminalAdapter = PluginExecutionBackendAdapter(definition.copy(
            capabilities = definition.capabilities.copy(terminal = true), handlers = definition.handlers.copy(terminal = "terminal")),
            capture, runtime, Provider { gateway }, {})
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(BinaryStreamChunk(ended = true))
        var closeResult = buildJsonObject { put("ok", true) }
        coEvery { runtime.invoke(any(), any(), "terminal", any(), any(), any(), "backend.invoke", any()) } answers {
            when ((arg<JsonObject>(3)["op"] as JsonPrimitive).content) {
                "start" -> buildJsonObject { put("tabId", "raw-tab") }
                "status" -> buildJsonObject { put("running", false); put("exitCode", 0) }
                "close" -> closeResult
                else -> error("Unexpected terminal operation")
            }
        }
        val provider = terminalAdapter.bind(context(), ref).terminalSessionProvider!!
        val owner = TerminalResourceOwner("caller.plugin", "resource")
        val id = provider.startPluginCommand("command", null, owner) {}
        for (result in listOf(
            buildJsonObject { put("ok", true) },
            buildJsonObject { put("ok", true); put("cleanupStatus", "UNKNOWN") },
            buildJsonObject { put("ok", true); put("cleanupStatus", "PENDING") },
            buildJsonObject { put("ok", false); put("cleanupStatus", "VERIFIED") },
            buildJsonObject { put("cleanupStatus", "VERIFIED") }
        )) {
            closeResult = result
            assertFalse(result.toString(), provider.closePluginTab(id, owner))
            assertNotNull(provider.pluginTabStatus(id, owner))
        }
        closeResult = buildJsonObject { put("ok", true); put("cleanupStatus", "VERIFIED") }
        assertTrue(provider.closePluginTab(id, owner))
        assertNull(provider.pluginTabStatus(id, owner))
        assertFalse(provider.closePluginTab(id, owner))
        val agentOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, "agent-owner")
        val owned = provider.startOwnedBackgroundCommand("command", null, false, agentOwner)
        assertEquals(com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.VERIFIED,
            provider.closeOwnedTab(owned, agentOwner)?.cleanup)
        assertNull(provider.closeOwnedTab(owned, agentOwner))
    }

    @Test fun agentOwnedUnknownCompletionRetainsItsOriginAndWaitsForExactAcknowledgement() = runBlocking<Unit> {
        val terminalAdapter = PluginExecutionBackendAdapter(definition.copy(
            capabilities = definition.capabilities.copy(terminal = true), handlers = definition.handlers.copy(terminal = "terminal")),
            capture, runtime, Provider { gateway }, {})
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(BinaryStreamChunk(ended = true))
        coEvery { runtime.invoke(any(), any(), "terminal", any(), any(), any(), "backend.invoke", any()) } answers {
            if ((arg<JsonObject>(3)["op"] as JsonPrimitive).content == "start") buildJsonObject { put("tabId", "remote") }
            else buildJsonObject { put("running", false); put("taskStatus", "UNKNOWN") }
        }
        val provider = terminalAdapter.bind(context(), ref).terminalSessionProvider!!
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "agent-origin")
        val completion = async(start = CoroutineStart.UNDISPATCHED) { provider.tabFinishedEvents.first() }
        val id = provider.startOwnedBackgroundCommand("command", "Title", true, owner)
        val event = withTimeout(5_000) { completion.await() }
        assertEquals(id, event.tabId)
        assertEquals("agent-origin", event.sourceSessionId)
        assertFalse(event.exitKnown)
        assertNotEquals(0, event.exitCode)
        assertEquals(owner, provider.listOwnedTabs(owner).single().runtimeOwner)
        assertTrue(provider.listOwnedTabs(RuntimeOwner(RuntimeOwnerKind.AGENT, "other")).isEmpty())
        assertEquals(listOf(event), provider.pendingFinishedEvents())
        provider.acknowledgeFinishedEvent(event.copy())
        assertEquals(listOf(event), provider.pendingFinishedEvents())
        provider.acknowledgeFinishedEvent(event)
        assertTrue(provider.pendingFinishedEvents().isEmpty())
    }

    @Test fun explicitUnknownStreamEvidenceOverridesLaterExitCodesInBothStatusAndCompletion() = runBlocking<Unit> {
        val terminalAdapter = PluginExecutionBackendAdapter(definition.copy(
            capabilities = definition.capabilities.copy(terminal = true), handlers = definition.handlers.copy(terminal = "terminal")),
            capture, runtime, Provider { gateway }, {})
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(
            BinaryStreamChunk(buildJsonObject { put("exitCode", 0); put("exitKnown", false) }),
            BinaryStreamChunk(buildJsonObject { put("exitCode", 0); put("exitKnown", true) }, ended = true))
        coEvery { runtime.invoke(any(), any(), "terminal", any(), any(), any(), "backend.invoke", any()) } answers {
            if ((arg<JsonObject>(3)["op"] as JsonPrimitive).content == "start") buildJsonObject { put("tabId", "remote") }
            else buildJsonObject {}
        }
        val provider = terminalAdapter.bind(context(), ref).terminalSessionProvider!!
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "origin")
        val completion = async(start = CoroutineStart.UNDISPATCHED) { provider.tabFinishedEvents.first() }
        val id = provider.startOwnedBackgroundCommand("command", "Title", true, owner)
        val event = withTimeout(5_000) { completion.await() }
        assertEquals(id, event.tabId)
        assertFalse(event.exitKnown)
        assertEquals(-1, event.exitCode)
        val tab = provider.listOwnedTabs(owner).single()
        assertFalse(tab.exitKnown)
        assertNull(tab.exitCode)
        assertEquals("UNKNOWN", tab.taskStatus)
    }

    @Test fun completedTerminalStreamsRequireAnExitCodeBeforeReportingKnownCompletion() = runBlocking<Unit> {
        for ((result, code) in listOf(
            buildJsonObject { put("exitKnown", true) } to null,
            buildJsonObject { put("exitCode", 0); put("exitKnown", true) } to 0,
            buildJsonObject { put("exitCode", 7) } to 7
        )) {
            val terminalAdapter = PluginExecutionBackendAdapter(definition.copy(
                capabilities = definition.capabilities.copy(terminal = true), handlers = definition.handlers.copy(terminal = "terminal")),
                capture, runtime, Provider { gateway }, {})
            every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(BinaryStreamChunk(result, ended = true))
            coEvery { runtime.invoke(any(), any(), "terminal", any(), any(), any(), "backend.invoke", any()) } answers {
                if ((arg<JsonObject>(3)["op"] as JsonPrimitive).content == "start") buildJsonObject { put("tabId", "remote") }
                else buildJsonObject {}
            }
            val provider = terminalAdapter.bind(context(), ref).terminalSessionProvider!!
            val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, "origin")
            val completion = async(start = CoroutineStart.UNDISPATCHED) { provider.tabFinishedEvents.first() }
            provider.startOwnedBackgroundCommand("command", "Title", true, owner)
            val event = withTimeout(5_000) { completion.await() }
            assertEquals(code != null, event.exitKnown)
            assertEquals(code ?: -1, event.exitCode)
            val tab = provider.listOwnedTabs(owner).single()
            assertEquals(code != null, tab.exitKnown)
            assertEquals(code, tab.exitCode)
            assertEquals(if (code == null) "UNKNOWN" else "EXITED", tab.taskStatus)
        }
    }

    @Test fun copiedDestinationPolicyIsCheckedBeforeTheBackendCanMutateEitherPath() {
        var denied = "writeFile" to "/protected"
        val reviews = reviews { if (denied in it.paths) throw PluginHostException("SYSTEM_DENIED", "denied endpoint") }
        val files = adapter.bind(context(), ref).fileAccess
        val bothWrites = listOf("writeFile" to "/source", "writeFile" to "/protected")
        for (op in listOf("copy", "rename", "move")) {
            val endpoints = if (op == "copy") bothWrites + ("readFile" to "/source") else bothWrites
            for (endpoint in endpoints) {
                denied = endpoint
                val count = reviews.size
                val exception = assertThrows(PluginHostException::class.java) {
                    when (op) {
                        "copy" -> files.copy("/source", "/protected", true)
                        "rename" -> files.rename("/source", "/protected")
                        else -> files.move("/source", "/protected", true)
                    }
                }
                assertEquals("SYSTEM_DENIED", exception.code)
                assertEquals(count + 1, reviews.size)
                assertEquals(endpoints, reviews.last().paths)
            }
        }
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { runtime.invokeBinary(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun sourceDestinationAndOverwriteChangeTheFileMutationReview() {
        val reviews = reviews()
        coEvery { runtime.invoke(any(), any(), "fs", any(), any(), any(), "backend.invoke", any()) } answers {
            val review = reviews.last()
            assertEquals(PluginApprovalOperation.WRITE_FILES, review.operation)
            assertEquals(arg<JsonObject>(3), review.details["args"])
            assertEquals(review.details, requireNotNull(review.session)["request"])
            buildJsonObject { put("ok", true) }
        }
        val files = adapter.bind(context(), ref).fileAccess
        files.copy("/a", "/b", false)
        files.copy("/a", "/c", false)
        files.copy("/else", "/b", false)
        files.copy("/a", "/b", true)
        files.rename("/a", "/b")
        files.move("/a", "/b", false)
        val sources = listOf("/a", "/a", "/else", "/a", "/a", "/a")
        val destinations = listOf("/b", "/c", "/b", "/b", "/b", "/b")
        assertEquals(6, reviews.size)
        for ((index, review) in reviews.withIndex()) {
            val writes = listOf("writeFile" to sources[index], "writeFile" to destinations[index])
            assertEquals(if (index < 4) writes + ("readFile" to sources[index]) else writes, review.paths)
            val args = review.details.getValue("args").jsonObject
            assertEquals(JsonPrimitive(destinations[index]), args["newPath"])
            assertEquals(JsonPrimitive(ref.workspaceId), args["workspaceId"])
            assertEquals(JsonPrimitive(definition.key), args["backendId"])
            assertEquals(if (index == 4) null else JsonPrimitive(index == 3), args["overwrite"])
        }
        assertEquals(6, reviews.map { it.session }.distinct().size)
    }

    @Test fun fileWritesBindAPrivateFrozenPayloadWithoutDisplayingTextOrBase64() {
        val original = "private-A".toByteArray()
        val changed = "private-B".toByteArray()
        val supplied = original.copyOf()
        val reviews = reviews { supplied.fill(0) }
        val sent = mutableListOf<ByteArray>()
        coEvery { runtime.invokeBinary(any(), any(), "fs", any(), any(), any(), "backend.invoke", any(), any()) } answers {
            val payload = arg<ByteArray>(8)
            sent += payload.copyOf()
            val review = reviews.last()
            assertEquals(arg<JsonObject>(3), review.details["args"])
            assertEquals(JsonPrimitive(payload.size), review.details["bytes"])
            assertEquals(JsonPrimitive(sha256Fingerprint(payload)), requireNotNull(review.session)["payloadFingerprint"])
            BinaryResult(buildJsonObject { put("ok", true) })
        }
        val files = adapter.bind(context(), ref).fileAccess
        files.writeBytes("/out", supplied)
        files.writeBytes("/out", changed)
        files.writeBytes("/out", original)
        files.writeFile("/out", "private-A", encoding = Charsets.UTF_16LE)
        files.writeBytes("/out", byteArrayOf())
        assertEquals(5, reviews.size)
        assertEquals(5, sent.size)
        listOf(original, changed, original, "private-A".toByteArray(Charsets.UTF_16LE), byteArrayOf()).forEachIndexed { i, bytes ->
            assertArrayEquals(bytes, sent[i])
            val text = reviews[i].details.toString()
            assertFalse(text.contains("private-"))
            if (bytes.isNotEmpty()) assertFalse(text.contains(Base64.getEncoder().encodeToString(bytes)))
        }
        assertEquals(reviews[0].details, reviews[1].details)
        assertNotEquals(reviews[0].session, reviews[1].session)
        assertEquals(reviews[0].session, reviews[2].session)
    }

    @Test fun anUnreviewableUploadHasNoSessionIdentityAndRejectionDoesNotConsumeInput() {
        val reviews = reviews { throw PluginHostException("USER_REJECTED", "not approved") }
        val input = "unread payload".byteInputStream()
        val bytes = input.available()
        val files = adapter.bind(context(), ref).fileAccess
        assertEquals("USER_REJECTED", assertThrows(PluginHostException::class.java) { files.writeStream("/out", input) }.code)
        val review = reviews.single()
        assertNull(review.session)
        assertEquals(listOf("writeFile" to "/out"), review.paths)
        assertEquals(JsonPrimitive("upload"), review.details["dispatch"])
        assertEquals(bytes, input.available())
        coVerify(exactly = 0) { runtime.uploadBinary(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun refusedFileReadsDoNotDispatchMetadataOrOpenAStream() {
        val reviews = reviews { throw PluginHostException("USER_REJECTED", "not approved") }
        val files = adapter.bind(context(), ref).fileAccess
        assertEquals("USER_REJECTED", assertThrows(PluginHostException::class.java) { files.exists("/file") }.code)
        assertEquals("USER_REJECTED", assertThrows(PluginHostException::class.java) { files.readBytes("/file") }.code)
        assertEquals(listOf("sync", "stream"), reviews.map { it.details.getValue("dispatch").jsonPrimitive.content })
        for (review in reviews) {
            assertEquals(listOf("readFile" to "/file"), review.paths)
            assertEquals(PluginApprovalOperation.READ_FILES, review.operation)
        }
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun streamReadEnforcesTheConsumersActualBoundWithoutLoadingTheWholeResponse() {
        every { runtime.invokeStream(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flowOf(
            BinaryStreamChunk(payload = ByteArray(64 * 1024) { 7 }), BinaryStreamChunk(ended = true))
        val files = adapter.bind(context(), ref).fileAccess
        assertThrows(FileReadTooLargeException::class.java) { files.readBytes("/large", 17) }
        coVerify(exactly = 0) { runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun nestedWorkspaceCapabilitiesRemainModelFactsAndNeverMapPathsToNativeFiles() {
        val workspace = adapter.parseWorkspaces(JsonArray(listOf(buildJsonObject {
            put("id", "opaque"); put("name", "Project"); put("path", "/native/looking/path")
            put("capabilities", buildJsonObject { put("createChild", false); put("delete", false); put("git", false) })
        }))).single()
        assertEquals(WorkspaceType.PLUGIN, workspace.type)
        assertFalse(workspace.canCreateChild)
        assertFalse(workspace.canDelete)
        assertFalse(workspace.canGit)
        assertEquals(WorkspaceRef.plugin("sample.plugin", "remote", "opaque"), workspace.ref)
        assertThrows(PluginHostException::class.java) { adapter.parseWorkspaces(JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("Missing identity")))))) }
    }
}
