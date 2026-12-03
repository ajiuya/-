package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginTypedRuntimeManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val empty = JsonObject(emptyMap())
    private fun plugins() = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "host/registry.json"))
    private suspend fun active(manager: PluginManager, resident: Boolean = true): PluginCapture {
        val manifest = PluginCoreFixtures.manifest(
            contributions = """"executionBackends":[{"id":"test","title":"Backend","capabilities":{"filesystem":true,"command":false},"handlers":{"fs":"files"}}],
                "workflows":[{"id":"test","title":"Workflow","handlers":{"startTurn":"start","cancelTurn":"cancel"}}],
                "sessions":[{"id":"test","title":"Sessions","handlers":{"readMessages":"read"}}]""",
            runtime = """{"type":"javascript","entry":"main.js","resident":$resident}""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf("main.js" to "// fixture".toByteArray())))
        return PluginCoreFixtures.activate(manager)
    }
    private fun context() = PluginRuntimeContext("/workspace", "session", "invocation") {}
        .withExecutionSource("test-source", RuntimeOwner(RuntimeOwnerKind.PLUGIN, "test-source"), null, null)
    private suspend fun failure(block: suspend () -> Unit): String = try { block(); error("Expected failure") }
        catch (error: PluginProcessException) { error.code }

    @Test(timeout = 20_000) fun eachNewMethodOnlyAllowsItsOwnDeclaredHandlersBeforeStartingAnyProcess() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        val source = context()
        try {
            for (method in listOf("backend.invoke", "workflow.invoke", "sessions.invoke")) {
                assertEquals("PLUGIN_HANDLER_UNDECLARED", failure {
                    runtime.invoke(capture, requireNotNull(capture.content.runtime), "undeclared", empty, source, { _, _ -> empty }, method)
                })
                assertEquals("PLUGIN_HANDLER_UNDECLARED", failure {
                    runtime.invokeBinary(capture, requireNotNull(capture.content.runtime), "undeclared", empty, source, { _, _ -> empty }, method)
                })
                assertEquals("PLUGIN_HANDLER_UNDECLARED", failure {
                    runtime.invokeStream(capture, requireNotNull(capture.content.runtime), "undeclared", empty, source, { _, _ -> empty }, method).collect { fail("No stream should start") }
                })
                assertEquals("PLUGIN_HANDLER_UNDECLARED", failure {
                    runtime.uploadBinary(capture, requireNotNull(capture.content.runtime), "undeclared", empty, source, { _, _ -> empty }, method, payload = flowOf(byteArrayOf(1)))
                })
            }
            assertEquals("PLUGIN_HANDLER_UNDECLARED", failure {
                runtime.invokeBinary(capture, requireNotNull(capture.content.runtime), "start", empty, source, { _, _ -> empty }, "backend.invoke")
            })
            assertEquals("PLUGIN_ARGUMENT_INVALID", failure {
                runtime.invokeBinary(capture, requireNotNull(capture.content.runtime), "files", empty, source, { _, _ -> empty }, "executionBackend.invoke")
            })
            assertTrue(factory.processes.isEmpty())
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun cleanupCaptureCannotUseNewMethodsOrUndeclaredHookHandlers() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        var checked = false
        plugins.registerLifecycleSink { event ->
            if (!event.capture.cleanup) return@registerLifecycleSink
            val cleanup = event.capture
            checked = true
            for (method in listOf("backend.invoke", "workflow.invoke", "sessions.invoke", "tool.invoke", "ui.invoke")) {
                assertEquals("PLUGIN_ARGUMENT_INVALID", failure {
                    runtime.invoke(cleanup, requireNotNull(cleanup.content.runtime), "files", empty, context(), { _, _ -> empty }, method)
                })
            }
            assertEquals("PLUGIN_HANDLER_UNDECLARED", failure {
                runtime.invoke(cleanup, requireNotNull(cleanup.content.runtime), "undeclared", empty, context(), { _, _ -> empty }, "hook.invoke")
            })
        }
        try {
            plugins.disable(capture.id)
            assertTrue(checked)
            assertTrue(factory.processes.isEmpty())
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test(timeout = 20_000) fun aNotSentWorkflowNegotiatesJsonOnTheSameNonresidentProcessAndKeepsTheCapturedHostCallback() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins, resident = false)
        val factory = PluginFakeProcessFactory()
        val runtime = PluginRuntimeManager(plugins, factory)
        val source = context()
        var callbacks = 0
        val host: suspend (String, JsonObject) -> kotlinx.serialization.json.JsonElement = { method, _ ->
            assertEquals("host.workflow.emit", method)
            callbacks++
            JsonPrimitive("event accepted")
        }
        try {
            val proof = runCatching {
                runtime.invokeStream(capture, requireNotNull(capture.content.runtime), "start", empty, source, host, "workflow.invoke").collect { fail("No binary request was sent") }
            }.exceptionOrNull()
            assertTrue(proof is PluginRequestNotSentException)
            val process = factory.processes.single()
            assertTrue(process.isAlive)
            assertTrue(process.messages.tryReceive().isFailure)
            val fallback = async { runtime.invoke(capture, requireNotNull(capture.content.runtime), "start", empty, source, host, "workflow.invoke") }
            val request = process.message()
            process.send(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", "event"); put("method", "host.workflow.emit"); put("params", empty)
            })
            assertEquals(JsonPrimitive("event accepted"), process.message()["result"])
            process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", request.getValue("id")); put("result", "done") })
            assertEquals(JsonPrimitive("done"), fallback.await())
            assertEquals(1, factory.launches.size)
            assertEquals(1, callbacks)
            assertTrue(runtime.closePluginAndAwait(capture.id))
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() } }
    }

    @Test fun nativeLaunchRootSurvivesAuthorityWrappersAndDoesNotReplaceTheLogicalTargetRoot() {
        val source = context().withNativeLaunchRoot("/native/workspace")
        val guarded = source.guarded {}
        assertTrue(source.sharesInvocation(guarded))
        val retained = guarded.withBackgroundAuthority(Any()).withIdleCallbacks()
            .withExecutionSource(requireNotNull(source.sourceIdentity), requireNotNull(source.runtimeOwner), null, null)
        assertEquals("/workspace", retained.workspacePath)
        assertEquals("/native/workspace", retained.nativeLaunchRoot)
        assertEquals(source.sessionId, retained.sessionId)
        assertEquals(source.invocationId, retained.invocationId)
    }

    @Test(timeout = 20_000) fun aLongStreamDoesNotBlockSameInvocationControlRequestsOrReleaseTheirNonresidentOwnerEarly() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins, resident = false)
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        var starts = 0
        val factory = object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE
            override fun containerPath(file: File) = file.absolutePath
            override fun createIpcConfig() = pipe.config()
            override suspend fun start(launch: PluginLocalLaunch): Process {
                starts++
                pipe.announce(process)
                return process
            }
        }
        val runtime = PluginRuntimeManager(plugins, factory)
        val source = context()
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        val consume = kotlinx.coroutines.CompletableDeferred<Unit>()
        var callbacks = 0
        val host: suspend (String, JsonObject) -> kotlinx.serialization.json.JsonElement = { method, _ ->
            assertEquals("host.app.info", method)
            callbacks++
            JsonPrimitive("captured")
        }
        try {
            val collecting = async {
                runtime.invokeStream(capture, requireNotNull(capture.content.runtime), "files", empty, source, host).collect {
                    if (!it.ended) { first.complete(Unit); consume.await() }
                }
            }
            pipe.authenticate(window = true)
            val stream = pipe.receive()
            pipe.send(BinaryFrameType.STREAM_DATA, stream.streamId, raw = byteArrayOf(1))
            first.await()
            for (operation in listOf("send", "status", "stop")) {
                val control = async {
                    runtime.invoke(capture, requireNotNull(capture.content.runtime), "files", buildJsonObject { put("op", operation) },
                        source, host, "backend.invoke")
                }
                val request = withTimeout(2_000) { pipe.receive() }
                assertEquals(BinaryFrameType.REQ, request.type)
                assertNotEquals(stream.streamId, request.streamId)
                val params = PluginBinaryCodec.decodeMeta(request.meta)["params"] as JsonObject
                assertEquals(JsonPrimitive(operation), (params["args"] as JsonObject)["op"])
                pipe.send(BinaryFrameType.REQ, 0x80000001u + callbacks.toUInt(), buildJsonObject { put("method", "host.app.info") })
                assertEquals(JsonPrimitive("captured"), PluginBinaryCodec.decodeMeta(pipe.receive().meta)["result"])
                pipe.send(BinaryFrameType.RESP, request.streamId, buildJsonObject { put("result", operation) })
                assertEquals(JsonPrimitive(operation), withTimeout(2_000) { control.await() })
                assertFalse(collecting.isCompleted)
                assertTrue(process.isAlive)
            }
            for (other in listOf(context(),
                source.withExecutionSource(Any(), requireNotNull(source.runtimeOwner), null, null),
                source.withNativeLaunchRoot("/another-native-root"))) {
                assertEquals("PLUGIN_BUSY", failure {
                    runtime.invoke(capture, requireNotNull(capture.content.runtime), "files", empty, other, host, "backend.invoke")
                })
            }
            assertEquals(3, callbacks)
            assertEquals(1, starts)
            pipe.send(BinaryFrameType.STREAM_END, stream.streamId, buildJsonObject { put("ok", true) })
            consume.complete(Unit)
            collecting.await()
            assertTrue(runtime.closePluginAndAwait(capture.id))
            assertFalse(process.isAlive)
        } finally { consume.complete(Unit); runtime.close(); withTimeout(5_000) { runtime.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun quiescenceCancelsAConsumerPausedAtWireEofAndDoesNotConvertUnknownCleanupToSuccess() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val pipe = PluginBinaryPipe()
        val delegate = PluginFakeProcess()
        val process = PluginCleanupProcess(delegate, com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN)
        val factory = object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE
            override fun containerPath(file: File) = file.absolutePath
            override fun createIpcConfig() = pipe.config()
            override suspend fun start(launch: PluginLocalLaunch): Process {
                pipe.announce(delegate)
                return process
            }
        }
        val runtime = PluginRuntimeManager(plugins, factory)
        val terminal = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            val collecting = async {
                runCatching {
                    runtime.invokeStream(capture, requireNotNull(capture.content.runtime), "files", empty, context(), { _, _ -> empty }).collect {
                        if (it.ended) { terminal.complete(Unit); kotlinx.coroutines.CompletableDeferred<Unit>().await() }
                    }
                }
            }
            pipe.authenticate()
            val request = pipe.receive()
            pipe.send(BinaryFrameType.STREAM_END, request.streamId, buildJsonObject { put("ok", true) })
            terminal.await()
            assertFalse(withTimeout(5_000) { runtime.closePluginAndAwait(capture.id) })
            assertTrue(withTimeout(5_000) { collecting.await() }.isFailure)
            assertFalse(runtime.closePluginAndAwait(capture.id))
            assertFalse(delegate.isAlive)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun managerBinaryReturnsBytesAndPluginCannotForgeTheLocalNotSentProofWithAnErrorCode() = runBlocking<Unit> {
        val plugins = plugins()
        val capture = active(plugins)
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val factory = object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE
            override fun containerPath(file: File) = file.absolutePath
            override fun createIpcConfig() = pipe.config()
            override suspend fun start(launch: PluginLocalLaunch): Process {
                assertEquals(RuntimeOwnerKind.PLUGIN, launch.runtimeOwner?.kind)
                pipe.announce(process)
                return process
            }
        }
        val runtime = PluginRuntimeManager(plugins, factory)
        val source = context()
        try {
            val call = async { runtime.invokeBinary(capture, requireNotNull(capture.content.runtime), "files", empty, source, { _, _ -> empty }) }
            pipe.authenticate()
            val request = pipe.receive()
            val bytes = byteArrayOf(0, -1, 127, -128)
            pipe.send(BinaryFrameType.RESP, request.streamId, buildJsonObject { put("size", bytes.size) }, bytes)
            assertArrayEquals(bytes, call.await().payload)
            val forged = async { runCatching { runtime.invokeBinary(capture, requireNotNull(capture.content.runtime), "files", empty, source, { _, _ -> empty }) }.exceptionOrNull() }
            val next = pipe.receive()
            pipe.send(BinaryFrameType.ERR, next.streamId, buildJsonObject { put("code", "PLUGIN_IPC_UNAVAILABLE") })
            val error = forged.await()
            assertTrue(error is PluginProcessException)
            assertFalse(error is PluginRequestNotSentException)
            assertEquals("PLUGIN_IPC_UNAVAILABLE", (error as PluginProcessException).code)
            assertTrue(runtime.closePluginAndAwait(capture.id))
            assertFalse(process.isAlive)
            assertTrue(process.messages.tryReceive().isFailure)
        } finally { runtime.close(); withTimeout(5_000) { runtime.awaitClosed() }; pipe.close() }
    }
}
