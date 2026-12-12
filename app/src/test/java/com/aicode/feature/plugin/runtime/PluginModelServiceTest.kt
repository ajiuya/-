package com.aicode.feature.plugin.runtime

import android.app.Application
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.OpenAIAdapter
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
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
class PluginModelServiceTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var fixture: PluginConversationFixture
    private lateinit var service: PluginModelService
    private lateinit var context: PluginInvocationContext
    private val providers = mockk<AIProviderRepository>()
    private val gateway = mockk<PluginHostGateway>()
    private val policyChecks = AtomicInteger()
    private val policyRequests = CopyOnWriteArrayList<JsonObject>()
    private var policyAllows = true
    private var stream: Flow<AIStreamChunk> = flowOf(AIStreamChunk.TextDelta("hello"), AIStreamChunk.Final(AIResponse("hello")))
    private val config = AIProviderConfig(id = "provider", name = "Provider", type = ProviderType.OPENAI,
        apiKey = "private-key", baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model"))

    @Before fun setup() = runBlocking<Unit> {
        fixture = PluginConversationFixture(temporary.root)
        fixture.install()
        context = fixture.context()
        coEvery { providers.getProviderById("provider") } returns config
        coEvery { gateway.requireCapability(any(), PluginCapability.MODEL_ACCESS) } coAnswers {
            val caller = firstArg<PluginInvocationContext>()
            fixture.capabilities.ensureLoaded()
            if (!fixture.capabilities.checkGranted(caller.capture, PluginCapability.MODEL_ACCESS)) throw PluginHostException("CAPABILITY_REQUIRED", "Model capability is unavailable")
        }
        coEvery { gateway.authorize(any(), "model.start", any(), PluginApprovalOperation.EXECUTE_TOOL, any(), any()) } coAnswers {
            firstArg<PluginInvocationContext>().checkCurrent()
            policyChecks.incrementAndGet()
            policyRequests += arg<JsonObject>(2)
            if (!policyAllows) throw PluginHostException("SYSTEM_DENIED", "Host policy denied this operation")
        }
        mockkConstructor(OpenAIAdapter::class)
        every { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) } answers { stream }
        service = modelService(Dispatchers.Default)
    }

    private fun modelService(dispatcher: CoroutineDispatcher) =
        PluginModelService(providers, fixture.factory, fixture.metadata, mockk(), ToolRegistry(), fixture.capabilities,
            Provider { gateway }, CoroutineScope(SupervisorJob() + dispatcher), System::currentTimeMillis, fixture.manager)

    @After fun close() { if (::service.isInitialized) service.close(); unmockkConstructor(OpenAIAdapter::class) }

    private fun createArgs() = buildJsonObject { put("providerId", "provider"); put("model", "model") }
    private suspend fun handle(): String {
        fixture.grantModel()
        return service.create(context, createArgs()).jsonObject.getValue("handle").jsonObject.getValue("id").jsonPrimitive.content
    }
    private fun startArgs(handle: String, content: String = "Hello") = buildJsonObject {
        put("handleId", handle); put("messages", JsonArray(listOf(buildJsonObject { put("role", "user"); put("content", content) })))
    }
    private suspend fun start(handle: String, content: String = "Hello") =
        service.start(context, startArgs(handle, content)).jsonObject.getValue("streamId").jsonPrimitive.content
    private suspend fun read(id: String, cursor: Int = 0) = service.read(context, buildJsonObject {
        put("streamId", id); put("cursor", cursor); put("waitMs", 2000)
    }).jsonObject
    private suspend fun terminal(id: String): JsonObject {
        var cursor = 0
        return withTimeout(5000) {
            while (true) {
                val result = read(id, cursor)
                cursor = result.getValue("cursor").jsonPrimitive.content.toInt()
                if (result.getValue("done").jsonPrimitive.content == "true") return@withTimeout result
            }
            @Suppress("UNREACHABLE_CODE") JsonObject(emptyMap())
        }
    }
    private suspend fun error(block: suspend () -> Any?): String = try { block(); throw AssertionError("Expected denial") }
        catch (failure: PluginHostException) { failure.code }

    @Test fun defaultModelCapabilityAllowsImmediateHandleCreation() = runBlocking<Unit> {
        val created = service.create(context, createArgs()).jsonObject.getValue("handle").jsonObject
        assertTrue(created.getValue("id").jsonPrimitive.content.isNotBlank())
        assertEquals("provider", created.getValue("providerId").jsonPrimitive.content)
        assertEquals("model", created.getValue("model").jsonPrimitive.content)
        assertFalse(created.toString().contains(config.apiKey))
        assertTrue(fixture.capabilities.checkGranted(fixture.capture, PluginCapability.MODEL_ACCESS))
        val grants = fixture.capabilities.grants.value
        fixture.grantModel()
        fixture.grantModel()
        assertEquals(grants, fixture.capabilities.grants.value)
        assertEquals(0, policyChecks.get())
    }

    @Test fun revokedModelCapabilityBlocksHandleCreationAndStartBeforeHostPolicy() = runBlocking<Unit> {
        val handle = handle()
        assertEquals(PluginOperationResult.Success, fixture.capabilities.revoke(fixture.capture.id, PluginCapability.MODEL_ACCESS))
        fixture.capabilities.ensureLoaded()
        assertFalse(fixture.capabilities.checkGranted(fixture.capture, PluginCapability.MODEL_ACCESS))
        assertEquals("CAPABILITY_REQUIRED", error { service.create(context, createArgs()) })
        assertEquals("CAPABILITY_REQUIRED", error { start(handle) })
        assertEquals(0, policyChecks.get())
        verify(exactly = 0) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
    }

    @Test fun eachStartChecksHostPolicyAndNeverReturnsCredentials() = runBlocking<Unit> {
        val handle = handle()
        val first = terminal(start(handle, "First request"))
        val second = terminal(start(handle, "Different request"))
        for (result in listOf(first, second)) {
            assertEquals("success", result.getValue("status").jsonPrimitive.content)
            assertEquals("hello", result.getValue("final").jsonObject.getValue("content").jsonPrimitive.content)
            assertFalse(result.toString().contains(config.apiKey))
        }
        assertEquals(2, policyChecks.get())
        assertEquals(listOf(startArgs(handle, "First request"), startArgs(handle, "Different request")),
            policyRequests.map { it.getValue("request") })
        assertNotEquals(policyRequests[0].getValue("executionSha256"), policyRequests[1].getValue("executionSha256"))
        policyAllows = false
        assertEquals("SYSTEM_DENIED", error { start(handle, "Denied request") })
        assertEquals(3, policyChecks.get())
        assertFalse(policyRequests.toString().contains(config.apiKey))
        verify(exactly = 2) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
    }

    @Test fun overBudgetRequestIsRejectedBeforeHostPolicyCheck() = runBlocking<Unit> {
        val handle = handle()
        val args = buildJsonObject {
            put("handleId", handle); put("messages", JsonArray(List(4) {
                buildJsonObject { put("role", "user"); put("content", "x".repeat(120_000)) }
            }))
        }
        assertEquals("CONTEXT_TOO_LARGE", error { service.start(context, args) })
        assertEquals(0, policyChecks.get())
    }

    @Test fun handleCannotCrossCallerSessionWorkspaceOrSource() = runBlocking<Unit> {
        val handle = handle()
        assertEquals("RESOURCE_NOT_FOUND", error { service.start(fixture.context(session = "chat-B"), startArgs(handle)) })
        assertEquals("RESOURCE_NOT_FOUND", error { service.start(fixture.context(workspace = "/other"), startArgs(handle)) })
        assertEquals("RESOURCE_NOT_FOUND", error { service.start(fixture.context(identity = Any()), startArgs(handle)) })
        assertEquals(0, policyChecks.get())
    }

    @Test fun sameSourceNewInvocationCanPollButCursorCannotReplayDeliveredChunks() = runBlocking<Unit> {
        val handle = handle()
        val id = start(handle)
        val result = service.read(fixture.context(), buildJsonObject { put("streamId", id); put("waitMs", 2000) }).jsonObject
        assertTrue(result.getValue("events").jsonArray.isNotEmpty())
        assertEquals("CURSOR_INVALID", error { read(id, 0) })
    }

    @Test fun terminalProviderErrorClearsTheHandleAndIsNotReportedAsSuccess() = runBlocking<Unit> {
        stream = flowOf(AIStreamChunk.Final(AIResponse("partial", stopReason = "refusal")))
        val handle = handle()
        val result = terminal(start(handle))
        assertEquals("error", result.getValue("status").jsonPrimitive.content)
        assertEquals("MODEL_TERMINAL_ERROR", result.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        assertEquals("HANDLE_NOT_FOUND", error { start(handle) })
    }

    @Test fun missingFinalIsAnErrorAndDoesNotFabricateCompletion() = runBlocking<Unit> {
        stream = flowOf(AIStreamChunk.TextDelta("partial"))
        val handle = handle()
        val result = terminal(start(handle))
        assertEquals("MODEL_INCOMPLETE", result.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
    }

    @Test fun cancellationStopsTheProviderAndPreservesCancelledTerminalStatus() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        stream = flow { try { started.complete(Unit); awaitCancellation() } finally { cancelled.complete(Unit) } }
        val handle = handle()
        val id = start(handle)
        withTimeout(5000) { started.await() }
        service.cancel(context, buildJsonObject { put("streamId", id) })
        withTimeout(5000) { cancelled.await() }
        assertEquals("cancelled", terminal(id).getValue("status").jsonPrimitive.content)
    }

    @Test fun concurrentStartsRespectStreamLimitAndCancellationReleasesCapacity() = runBlocking<Unit> {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val stopped = Channel<Unit>(Channel.UNLIMITED)
        stream = flow {
            try { started.send(Unit); awaitCancellation() }
            finally { stopped.trySend(Unit) }
        }
        val handle = handle()
        val ids = coroutineScope {
            List(8) { index -> async(Dispatchers.Default) { start(handle, "Concurrent request $index") } }.awaitAll()
        }
        withTimeout(5000) { repeat(8) { started.receive() } }
        assertEquals(8, ids.toSet().size)
        assertEquals("STREAM_LIMIT", error { start(handle, "Over limit") })
        assertEquals(9, policyChecks.get())
        coVerify(exactly = 1) { anyConstructed<OpenAIAdapter>().close() }
        verify(exactly = 8) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
        service.cancel(context, buildJsonObject { put("streamId", ids.first()) })
        withTimeout(5000) { stopped.receive() }
        assertEquals("cancelled", terminal(ids.first()).getValue("status").jsonPrimitive.content)
        val replacement = start(handle, "Replacement request")
        withTimeout(5000) { started.receive() }
        assertEquals(10, policyChecks.get())
        for (id in ids.drop(1) + replacement) service.cancel(context, buildJsonObject { put("streamId", id) })
        withTimeout(5000) { repeat(8) { stopped.receive() } }
    }

    @Test fun pluginCloseDuringProviderConstructionReleasesRejectedProvider() = runBlocking<Unit> {
        val handle = handle()
        coEvery { fixture.general.maxNetworkRetries() } coAnswers {
            service.closePlugin(context.capture.id)
            2
        }
        assertEquals("HANDLE_NOT_FOUND", error { start(handle) })
        coVerify(exactly = 1) { anyConstructed<OpenAIAdapter>().close() }
        verify(exactly = 0) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
    }

    @Test fun cancelledCallerCannotPublishANewlyConstructedProvider() = runBlocking<Unit> {
        val handle = handle()
        val pending = async(start = CoroutineStart.LAZY) { start(handle) }
        coEvery { fixture.general.maxNetworkRetries() } coAnswers {
            pending.cancel()
            2
        }
        pending.join()
        assertTrue(pending.isCancelled)
        coVerify(exactly = 1) { anyConstructed<OpenAIAdapter>().close() }
        verify(exactly = 0) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
    }

    @Test fun cancelAndCloseBeforeFirstDispatchStillReleaseProvidersExactlyOnce() = runBlocking<Unit> {
        val dispatcher = StandardTestDispatcher()
        service.close()
        service = modelService(dispatcher)
        val handle = handle()
        val id = start(handle)
        start(handle)
        service.cancel(context, buildJsonObject { put("streamId", id) })
        service.close()
        dispatcher.scheduler.runCurrent()
        coVerify(exactly = 2) { anyConstructed<OpenAIAdapter>().close() }
        verify(exactly = 0) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
    }

    @Test fun unreadBufferOverflowCancelsAndReleasesHandle() = runBlocking<Unit> {
        val cancelled = CompletableDeferred<Unit>()
        stream = flow {
            try { repeat(2048) { emit(AIStreamChunk.TextDelta("x".repeat(16 * 1024))) } }
            finally { cancelled.complete(Unit) }
        }
        val handle = handle()
        val id = start(handle)
        withTimeout(5000) { cancelled.await() }
        assertEquals("STREAM_BUFFER_OVERFLOW", terminal(id).getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        assertEquals("HANDLE_NOT_FOUND", error { start(handle) })
    }

    @Test fun disableEnableRestoresDefaultCapabilityButCannotRevivePreviousHandleOrGrant() = runBlocking<Unit> {
        val oldHandle = handle()
        val previous = fixture.capture
        val previousGrant = fixture.capabilities.grants.value.getValue("${previous.id}:MODEL_ACCESS")
        assertEquals(PluginOperationResult.Success, fixture.manager.disable(previous.id))
        assertFalse(fixture.capabilities.checkGranted(previous, PluginCapability.MODEL_ACCESS))
        fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        context = fixture.context()
        assertNotEquals(previous.activationEpoch, fixture.capture.activationEpoch)
        assertTrue(fixture.capabilities.checkGranted(fixture.capture, PluginCapability.MODEL_ACCESS))
        assertFalse(fixture.capabilities.checkGranted(previous, PluginCapability.MODEL_ACCESS))
        assertNotEquals(previousGrant, fixture.capabilities.grants.value.getValue("${previous.id}:MODEL_ACCESS"))
        assertEquals("HANDLE_NOT_FOUND", error { start(oldHandle) })
        assertEquals(0, policyChecks.get())
        assertEquals("success", terminal(start(handle())).getValue("status").jsonPrimitive.content)
    }

    @Test fun managerDisableStopsIdleProviderWithoutSourceNotificationOrCleanupTick() = runBlocking<Unit> {
        val dispatcher = StandardTestDispatcher()
        service.close()
        service = modelService(dispatcher)
        val original = context
        context = PluginInvocationContext(original.capture, original.execution, original.workspacePath, original.sessionId,
            original.dataDirectory, fixture.changes, sourceIdentity = original.sourceIdentity,
            runtimeOwner = original.runtimeOwner, sourceCheck = original::checkSourceCurrent)
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        stream = flow { try { entered.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) } }
        val previous = handle()
        val id = start(previous)
        dispatcher.scheduler.runCurrent()
        assertTrue(entered.isCompleted)
        assertFalse(stopped.isCompleted)
        assertEquals(PluginOperationResult.Success, fixture.manager.disable(original.capture.id))
        dispatcher.scheduler.runCurrent()
        assertTrue("Disable must stop the stream before periodic cleanup", stopped.isCompleted)
        coVerify(exactly = 1) { anyConstructed<OpenAIAdapter>().close() }
        fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        context = fixture.context()
        assertEquals("HANDLE_NOT_FOUND", error { start(previous) })
        assertEquals("STREAM_NOT_FOUND", error { read(id) })
    }

    @Test fun cleanupToleratesReentrantRevocationWhileCheckingTwoHandles() = runBlocking<Unit> {
        service.close()
        service = modelService(StandardTestDispatcher())
        val original = context
        val script = original.capture.installDir.resolve("module.py")
        val bytes = script.readBytes()
        var invalidateOnCheck = false
        context = PluginInvocationContext(original.capture, original.execution, original.workspacePath, original.sessionId,
            original.dataDirectory, fixture.changes, sourceIdentity = original.sourceIdentity, runtimeOwner = original.runtimeOwner) {
            if (invalidateOnCheck) {
                invalidateOnCheck = false
                script.appendText("changed")
                original.capture.checkCurrent()
            }
        }
        val first = handle()
        context = original
        val second = handle()
        assertNotEquals(first, second)
        invalidateOnCheck = true
        try {
            assertEquals("HANDLE_NOT_FOUND", error { start(second) })
            assertFalse(invalidateOnCheck)
            assertNull(fixture.manager.capture(original.capture.id))
            assertEquals(0, policyChecks.get())
        } finally {
            script.writeBytes(bytes)
        }
        fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        context = fixture.context()
        assertEquals("HANDLE_NOT_FOUND", error { start(first) })
        assertNotEquals(second, handle())
    }

    @Test fun delayedRevocationCannotCloseReactivatedStreamHandleOrPendingCreate() = runBlocking<Unit> {
        service.close()
        val previous = context.capture
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = fixture.manager.registerRevocationListener { id ->
            if (id == previous.id) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "Delayed revocation timed out" }
            }
        }
        service = modelService(Dispatchers.Default)
        val script = previous.installDir.resolve("module.py")
        val original = script.readBytes()
        script.appendText("changed")
        val invalidation = async(Dispatchers.IO) { runCatching { previous.checkCurrent() }.exceptionOrNull() }
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        stream = flow {
            started.complete(Unit)
            finish.await()
            emit(AIStreamChunk.Final(AIResponse("fresh")))
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            script.writeBytes(original)
            fixture.capture = PluginCoreFixtures.activate(fixture.manager)
            context = fixture.context()
            assertNotEquals(previous.activationEpoch, context.capture.activationEpoch)
            val fresh = handle()
            val id = start(fresh)
            withTimeout(5000) { started.await() }
            val pending = duringProviderRead({ handle() }) {
                release.countDown()
                val failure = withTimeout(5000) { invalidation.await() }
                assertEquals(PluginErrorCode.CONTENT_CHANGED, (failure as? PluginCaptureException)?.error?.code)
            }
            finish.complete(Unit)
            assertEquals("fresh", terminal(id).getValue("final").jsonObject.getValue("content").jsonPrimitive.content)
            assertEquals("success", terminal(start(fresh)).getValue("status").jsonPrimitive.content)
            assertEquals("success", terminal(start(pending.getOrThrow())).getValue("status").jsonPrimitive.content)
        } finally {
            release.countDown()
            blocker.close()
            finish.complete(Unit)
            invalidation.await()
        }
    }

    @Test fun pluginCloseDuringCapabilityCheckInvalidatesPendingCreate() = runBlocking<Unit> {
        coEvery { gateway.requireCapability(context, PluginCapability.MODEL_ACCESS) } coAnswers {
            fixture.grantModel()
            yield()
            service.closePlugin(context.capture.id)
        }
        assertEquals("PLUGIN_INACTIVE", error { service.create(context, createArgs()) })
    }

    @Test fun pluginCloseRemovesStreamsWhoseHandlesAlreadyFailed() = runBlocking<Unit> {
        stream = flowOf(AIStreamChunk.Final(AIResponse("partial", stopReason = "refusal")))
        val id = start(handle())
        assertEquals("error", terminal(id).getValue("status").jsonPrimitive.content)
        service.closePlugin(context.capture.id)
        assertEquals("STREAM_NOT_FOUND", error { read(id) })
    }

    private suspend fun <T> duringProviderRead(request: suspend () -> T, whilePaused: suspend () -> Unit): Result<T> = coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { providers.getProviderById("provider") } coAnswers {
            if (entered.complete(Unit)) release.await()
            config
        }
        val pending = async { runCatching { request() } }
        try {
            withTimeout(5000) { entered.await() }
            whilePaused()
        } finally {
            release.complete(Unit)
        }
        withTimeout(5000) { pending.await() }
    }

    @Test fun serviceCloseRejectsCreateSuspendedDuringProviderRead() = runBlocking<Unit> {
        val pending = duringProviderRead({ handle() }) { service.close() }
        assertEquals("MODEL_CLOSED", error { handle() })
        assertEquals("In-flight create published a handle after service close", "MODEL_CLOSED",
            (pending.exceptionOrNull() as? PluginHostException)?.code)
    }

    @Test fun pluginCloseRejectsOnlyEarlierCreatesAndRestoresAllHandleSlots() = runBlocking<Unit> {
        lateinit var replacement: String
        val pending = duringProviderRead({ handle() }) {
            service.closePlugin(context.capture.id)
            replacement = handle()
        }
        assertEquals("In-flight create published a handle after plugin close", "PLUGIN_INACTIVE",
            (pending.exceptionOrNull() as? PluginHostException)?.code)
        assertEquals("success", terminal(start(replacement)).getValue("status").jsonPrimitive.content)
        repeat(15) { handle() }
        assertEquals("HANDLE_LIMIT", error { handle() })
    }

    @Test fun pluginCloseDoesNotInvalidateAnotherPluginsPendingCreate() = runBlocking<Unit> {
        val manifest = PluginCoreFixtures.manifest(id = "other.plugin",
            contributions = """"modelAccess":{"purpose":"Run model completions"}""")
        PluginCoreFixtures.install(fixture.manager, PluginCoreFixtures.archive(manifest))
        fixture.capture = PluginCoreFixtures.activate(fixture.manager, "other.plugin")
        val other = fixture.context()
        fixture.capture = context.capture
        val existing = service.create(other, createArgs()).jsonObject.getValue("handle").jsonObject.getValue("id").jsonPrimitive.content
        val pending = duringProviderRead({ handle() }) { service.closePlugin(other.capture.id) }
        assertEquals("HANDLE_NOT_FOUND", error { service.start(other, startArgs(existing)) })
        assertEquals("success", terminal(start(pending.getOrThrow())).getValue("status").jsonPrimitive.content)
    }

    @Test fun disableAndReenableDuringProviderReadRejectsTheOldCapture() = runBlocking<Unit> {
        val previous = context.capture
        val pending = duringProviderRead({ handle() }) {
            assertEquals(PluginOperationResult.Success, fixture.manager.disable(previous.id))
            fixture.capture = PluginCoreFixtures.activate(fixture.manager)
        }
        assertNotEquals(previous.activationEpoch, fixture.capture.activationEpoch)
        assertEquals(PluginErrorCode.STALE_CAPTURE, (pending.exceptionOrNull() as? PluginCaptureException)?.error?.code)
        context = fixture.context()
        assertEquals("success", terminal(start(handle())).getValue("status").jsonPrimitive.content)
    }

    @Test fun handleCloseDuringStartProviderReadPreventsStreamDispatch() = runBlocking<Unit> {
        val handle = handle()
        val pending = duringProviderRead({ start(handle) }) {
            service.close(context, buildJsonObject { put("handleId", handle) })
        }
        assertEquals("HANDLE_NOT_FOUND", error { pending.getOrThrow() })
        verify(exactly = 0) { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) }
    }

    @Test fun utf8BatchesDrainBeforeFinalAndFitRuntimeReplyBudget() = runBlocking<Unit> {
        val closed = CompletableDeferred<Unit>()
        coEvery { anyConstructed<OpenAIAdapter>().close() } coAnswers { closed.complete(Unit); Unit }
        val delta = "中".repeat(346)
        val content = delta.repeat(500)
        stream = flow {
            repeat(500) { emit(AIStreamChunk.TextDelta(delta)) }
            emit(AIStreamChunk.Final(AIResponse(content)))
        }
        val id = start(handle())
        withTimeout(5000) { closed.await() }
        var cursor = 0
        val received = StringBuilder()
        while (cursor < 500) {
            val result = service.read(context, buildJsonObject {
                put("streamId", id); put("cursor", cursor); put("maxEvents", 500); put("waitMs", 0)
            }).jsonObject
            val replyBytes = buildJsonObject { put("result", result) }.toString().toByteArray(Charsets.UTF_8).size
            assertTrue("Model reply requires $replyBytes UTF-8 bytes", replyBytes <= PLUGIN_MAX_LINE_BYTES)
            val events = result.getValue("events").jsonArray
            assertTrue(events.isNotEmpty())
            assertTrue(events.toString().toByteArray(Charsets.UTF_8).size <= 256 * 1024)
            for (event in events) {
                val text = event.jsonObject.getValue("text").jsonPrimitive.content
                assertEquals(delta, text)
                received.append(text)
            }
            cursor += events.size
            assertEquals(JsonPrimitive(cursor), result["cursor"])
            assertEquals(JsonPrimitive(cursor == 500), result["done"])
            if (cursor == 500) {
                assertEquals(JsonPrimitive("success"), result["status"])
                assertEquals(content, result.getValue("final").jsonObject.getValue("content").jsonPrimitive.content)
            } else {
                assertFalse("status" in result)
                assertFalse("final" in result)
            }
        }
        assertEquals(500, cursor)
        assertEquals(content, received.toString())
    }

    @Test fun allTerminalStatusesWaitForEventAndSizeLimitedBatchesToDrain() = runBlocking<Unit> {
        val closed = Channel<Unit>(Channel.UNLIMITED)
        coEvery { anyConstructed<OpenAIAdapter>().close() } coAnswers { closed.send(Unit) }
        for (status in listOf("success", "error", "cancelled")) {
            val queued = CompletableDeferred<Unit>()
            val bySize = status == "success"
            val texts = List(if (bySize) 17 else 5) { "part-$it".padEnd(if (bySize) 16 * 1024 else 8, 'x') }
            stream = flow {
                texts.forEach { emit(AIStreamChunk.TextDelta(it)) }
                when (status) {
                    "success" -> emit(AIStreamChunk.Final(AIResponse("ok")))
                    "error" -> emit(AIStreamChunk.Final(AIResponse("partial", stopReason = "refusal")))
                    else -> { queued.complete(Unit); awaitCancellation() }
                }
            }
            val id = start(handle())
            if (status == "cancelled") {
                withTimeout(5000) { queued.await() }
                service.cancel(context, buildJsonObject { put("streamId", id) })
            }
            withTimeout(5000) { closed.receive() }
            var cursor = 0
            while (cursor < texts.size) {
                val result = service.read(context, buildJsonObject {
                    put("streamId", id); put("cursor", cursor); put("maxEvents", if (bySize) 500 else 2); put("waitMs", 0)
                }).jsonObject
                val events = result.getValue("events").jsonArray
                assertTrue(events.isNotEmpty())
                if (bySize) assertTrue(events.sumOf { it.toString().length } <= 256 * 1024)
                else assertEquals(minOf(2, texts.size - cursor), events.size)
                for (event in events) assertEquals(texts[cursor++], event.jsonObject.getValue("text").jsonPrimitive.content)
                val drained = cursor == texts.size
                assertEquals(JsonPrimitive(cursor), result["cursor"])
                assertEquals(JsonPrimitive(drained), result["done"])
                assertEquals(if (drained) JsonPrimitive(status) else null, result["status"])
                assertEquals(drained && status == "success", "final" in result)
                assertEquals(drained && status == "error", "error" in result)
            }
        }
    }

    @Test fun closeRaceDoesNotLeaveProviderStreamRunning() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        stream = flow { try { entered.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) } }
        val handle = handle()
        start(handle)
        withTimeout(5000) { entered.await() }
        coroutineScope { List(8) { async(Dispatchers.Default) { runCatching { service.close(context, buildJsonObject { put("handleId", handle) }) } } }.awaitAll() }
        withTimeout(5000) { stopped.await() }
        assertEquals("HANDLE_NOT_FOUND", error { start(handle) })
    }

    @Test fun revokedSourceRejectsLateReadInsteadOfMovingToAnotherWorkspace() = runBlocking<Unit> {
        val id = start(handle())
        fixture.current = false
        fixture.changes.emit(Unit)
        try { read(id); fail("Expected stale source cancellation") } catch (_: kotlinx.coroutines.CancellationException) { }
    }
}
