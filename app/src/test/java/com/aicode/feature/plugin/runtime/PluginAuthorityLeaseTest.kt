package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginManager
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginAuthorityLeaseTest {
    @get:Rule val temporary = TemporaryFolder()
    private val empty = JsonObject(emptyMap())
    private fun source(check: () -> Unit = {}) = PluginRuntimeContext("/logical/workspace", "session", "invocation", check)
        .withExecutionSource(Any(), RuntimeOwner(RuntimeOwnerKind.PLUGIN, "fixture-owner"), null, null)
        .withNativeLaunchRoot("/native/workspace")
    private fun hostMeta(streamed: Boolean = false) = buildJsonObject {
        put("method", "host.app.info")
        if (streamed) put("streamed", true)
    }

    @Test(timeout = 20_000) fun shortControlReturnsBeforePendingCallbackAndLongStreamWithoutCancellingTheCapturedAuthority() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val budget = PluginRequestBudget(1)
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config(), hostBudget = budget)
        val context = source()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean()
        val wrongHost = AtomicInteger()
        try {
            pipe.announce(process)
            val control = async {
                transport.request("backend.invoke", empty, context, { _, _ ->
                    entered.complete(Unit)
                    try { finish.await(); JsonPrimitive("original-source") }
                    finally { if (!finish.isCompleted) cancelled.set(true) }
                }, 10_000)
            }
            pipe.authenticate()
            val short = pipe.receive()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, hostMeta())
            entered.await()
            val stream = async {
                transport.requestStream("backend.invoke", empty, context.guarded(context.checkCurrent), { _, _ ->
                    wrongHost.incrementAndGet(); JsonPrimitive("wrong-source")
                }, 10_000).collect { }
            }
            val long = pipe.receive()
            pipe.send(BinaryFrameType.RESP, short.streamId, buildJsonObject { put("result", "control-done") })
            assertEquals(JsonPrimitive("control-done"), control.await())
            assertFalse(cancelled.get())
            assertFalse(transport.isClosed)
            pipe.send(BinaryFrameType.STREAM_END, long.streamId, buildJsonObject { put("ok", true) })
            stream.await()
            assertTrue(transport.hasLiveCallbacks)
            assertFalse(budget.acquire())
            finish.complete(Unit)
            val answer = pipe.receive()
            assertEquals(BinaryFrameType.RESP, answer.type)
            assertEquals(0x80000001u, answer.streamId)
            assertEquals(JsonPrimitive("original-source"), PluginBinaryCodec.decodeMeta(answer.meta)["result"])
            assertEquals(0, wrongHost.get())
            assertFalse(cancelled.get())
            transport.close()
            assertEquals(LocalRuntimeCleanup.VERIFIED, withTimeout(5_000) { transport.awaitClosed() })
            assertTrue(budget.acquire()); budget.release()
        } finally { finish.complete(Unit); transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun fragmentedCallbackPreparedByControlCanStartAfterControlReturnsWhileTheOriginalStreamStillRuns() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        val context = source()
        val calls = AtomicInteger()
        val wrongHost = AtomicInteger()
        try {
            pipe.announce(process)
            val control = async { transport.request("backend.invoke", empty, context, { _, _ ->
                calls.incrementAndGet(); JsonPrimitive("pinned-source")
            }, 10_000) }
            pipe.authenticate()
            val short = pipe.receive()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, hostMeta(streamed = true))
            val stream = async { transport.requestStream("backend.invoke", empty, context, { _, _ ->
                wrongHost.incrementAndGet(); JsonPrimitive("wrong-source")
            }, 10_000).collect { } }
            val long = pipe.receive()
            pipe.send(BinaryFrameType.RESP, short.streamId, buildJsonObject { put("result", "done") })
            control.await()
            assertEquals(0, calls.get())
            pipe.send(BinaryFrameType.STREAM_END, 0x80000001u)
            val callback = pipe.receive()
            assertEquals(0x80000001u, callback.streamId)
            assertEquals(JsonPrimitive("pinned-source"), PluginBinaryCodec.decodeMeta(callback.meta)["result"])
            assertEquals(1, calls.get())
            assertEquals(0, wrongHost.get())
            assertFalse(transport.isClosed)
            pipe.send(BinaryFrameType.STREAM_END, long.streamId)
            stream.await()
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 30_000) fun cancellingEitherConcurrentRequestLeavesTheOriginalCallbackAndTheOtherRequestAliveAndKeepsUnknownCleanup() = runBlocking<Unit> {
        for (cancelStream in listOf(false, true)) {
            val pipe = PluginBinaryPipe()
            val delegate = PluginFakeProcess()
            val process = PluginCleanupProcess(delegate, LocalRuntimeCleanup.UNKNOWN)
            val budget = PluginRequestBudget(1)
            val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config(), hostBudget = budget)
            val context = source()
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val callbackCancelled = AtomicBoolean()
            val wrongHost = AtomicInteger()
            try {
                pipe.announce(delegate)
                val control = async { transport.request("backend.invoke", empty, context, { _, _ ->
                    entered.complete(Unit)
                    try { finish.await(); JsonPrimitive("original") }
                    finally { if (!finish.isCompleted) callbackCancelled.set(true) }
                }, 10_000) }
                pipe.authenticate()
                val short = pipe.receive()
                pipe.send(BinaryFrameType.REQ, 0x80000001u, hostMeta())
                entered.await()
                val stream = async { transport.requestStream("backend.invoke", empty, context, { _, _ ->
                    wrongHost.incrementAndGet(); JsonPrimitive("wrong")
                }, 10_000).collect { } }
                val long = pipe.receive()
                if (cancelStream) stream.cancelAndJoin() else control.cancelAndJoin()
                val cancel = pipe.receive()
                val cancelledId = if (cancelStream) long.streamId else short.streamId
                assertEquals(BinaryFrameType.STREAM_END, cancel.type)
                assertEquals(cancelledId, cancel.streamId)
                assertEquals(JsonPrimitive(true), PluginBinaryCodec.decodeMeta(cancel.meta)["cancelled"])
                pipe.send(BinaryFrameType.STREAM_END, cancelledId, buildJsonObject { put("cancelled", true) })
                assertFalse(callbackCancelled.get())
                assertFalse(transport.isClosed)
                assertTrue(delegate.isAlive)
                finish.complete(Unit)
                val response = pipe.receive()
                assertEquals(0x80000001u, response.streamId)
                assertEquals(JsonPrimitive("original"), PluginBinaryCodec.decodeMeta(response.meta)["result"])
                if (cancelStream) {
                    pipe.send(BinaryFrameType.RESP, short.streamId, buildJsonObject { put("result", "survived") })
                    assertEquals(JsonPrimitive("survived"), control.await())
                } else {
                    pipe.send(BinaryFrameType.STREAM_DATA, long.streamId, raw = byteArrayOf(-1))
                    pipe.send(BinaryFrameType.STREAM_END, long.streamId, buildJsonObject { put("ok", true) })
                    stream.await()
                }
                assertEquals(0, wrongHost.get())
                assertFalse(callbackCancelled.get())
                transport.close()
                assertEquals(LocalRuntimeCleanup.UNKNOWN, withTimeout(5_000) { transport.awaitClosed() })
                assertTrue(budget.acquire()); budget.release()
            } finally { finish.complete(Unit); transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
        }
    }

    @Test(timeout = 20_000) fun revokingTheCapturedSourceAfterShortControlReturnsCancelsItsCallbackAndLongStream() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val delegate = PluginFakeProcess()
        val process = PluginCleanupProcess(delegate, LocalRuntimeCleanup.UNKNOWN)
        val current = AtomicBoolean(true)
        val context = source { if (!current.get()) throw PluginProcessException("SOURCE_REVOKED", "Fixture revoked") }
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        try {
            pipe.announce(delegate)
            val control = async { transport.request("backend.invoke", empty, context, { _, _ ->
                entered.complete(Unit)
                try { CompletableDeferred<Unit>().await(); empty }
                finally { cancelled.complete(Unit) }
            }, 10_000) }
            pipe.authenticate()
            val short = pipe.receive()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, hostMeta())
            entered.await()
            val stream = async { runCatching { transport.requestStream("backend.invoke", empty, context, { _, _ -> empty }, 10_000).collect { } } }
            val long = pipe.receive()
            pipe.send(BinaryFrameType.RESP, short.streamId, buildJsonObject { put("result", "done") })
            control.await()
            current.set(false)
            pipe.send(BinaryFrameType.STREAM_DATA, long.streamId, raw = byteArrayOf(1))
            assertTrue(withTimeout(5_000) { stream.await() }.isFailure)
            withTimeout(5_000) { cancelled.await() }
            assertEquals(LocalRuntimeCleanup.UNKNOWN, withTimeout(5_000) { transport.awaitClosed() })
            assertFalse(delegate.isAlive)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 30_000) fun nonresidentManagerKeepsRunningCallbacksAfterBothControlAndStreamReturnWithoutAllowingAnotherSource() = runBlocking<Unit> {
        managerKeepsCallbacks(cancelControl = false)
    }

    @Test(timeout = 30_000) fun nonresidentManagerDoesNotRetireTheStreamOrPendingCallbackWhenTheFirstControlIsCancelled() = runBlocking<Unit> {
        managerKeepsCallbacks(cancelControl = true)
    }

    private suspend fun managerKeepsCallbacks(cancelControl: Boolean) = kotlinx.coroutines.coroutineScope {
        val plugins = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "host/registry.json"))
        val manifest = PluginCoreFixtures.manifest(contributions = """"executionBackends":[{"id":"test","title":"Backend","capabilities":{"filesystem":true,"command":false},"handlers":{"fs":"files"}}]""",
            runtime = """{"type":"javascript","entry":"main.js","resident":false}""")
        PluginCoreFixtures.install(plugins, PluginCoreFixtures.archive(manifest, listOf("main.js" to "// fixture".toByteArray())))
        val capture = PluginCoreFixtures.activate(plugins)
        val pipe = PluginBinaryPipe()
        val delegate = PluginFakeProcess()
        val process = PluginCleanupProcess(delegate, LocalRuntimeCleanup.UNKNOWN)
        var starts = 0
        val factory = object : PluginRuntimeProcessFactory {
            override suspend fun captureProfile() = ContainerProfile.BUILTIN_ALPINE
            override fun containerPath(file: File) = file.absolutePath
            override fun createIpcConfig() = pipe.config()
            override suspend fun start(launch: PluginLocalLaunch): Process {
                starts++
                pipe.announce(delegate)
                return process
            }
        }
        val runtime = PluginRuntimeManager(plugins, factory)
        val context = source()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val wrongHost = AtomicInteger()
        val host: suspend (String, JsonObject) -> JsonElement = { _, _ -> entered.complete(Unit); finish.await(); JsonPrimitive("source") }
        try {
            val control = async { runtime.invoke(capture, requireNotNull(capture.content.runtime), "files", empty, context, host, "backend.invoke") }
            pipe.authenticate()
            val short = pipe.receive()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, hostMeta())
            entered.await()
            val stream = async { runtime.invokeStream(capture, requireNotNull(capture.content.runtime), "files", empty, context, { _, _ ->
                wrongHost.incrementAndGet(); empty
            }).collect { } }
            val long = pipe.receive()
            if (cancelControl) {
                control.cancelAndJoin()
                val cancel = pipe.receive()
                assertEquals(BinaryFrameType.STREAM_END, cancel.type)
                assertEquals(short.streamId, cancel.streamId)
                assertEquals(JsonPrimitive(true), PluginBinaryCodec.decodeMeta(cancel.meta)["cancelled"])
                pipe.send(BinaryFrameType.STREAM_END, short.streamId, buildJsonObject { put("cancelled", true) })
            } else {
                pipe.send(BinaryFrameType.RESP, short.streamId, buildJsonObject { put("result", "done") })
                control.await()
            }
            pipe.send(BinaryFrameType.STREAM_DATA, long.streamId, raw = byteArrayOf(1))
            pipe.send(BinaryFrameType.STREAM_END, long.streamId)
            stream.await()
            assertTrue(delegate.isAlive)
            val rejected = runCatching { runtime.invoke(capture, requireNotNull(capture.content.runtime), "files", empty,
                context.withExecutionSource(Any(), requireNotNull(context.runtimeOwner), null, null), host, "backend.invoke") }.exceptionOrNull()
            assertEquals("PLUGIN_BUSY", (rejected as PluginProcessException).code)
            assertEquals(1, starts)
            assertEquals(0, wrongHost.get())
            finish.complete(Unit)
            withTimeout(5_000) { process.stopped.await() }
            assertFalse(runtime.closePluginAndAwait(capture.id))
            assertFalse(delegate.isAlive)
        } finally { finish.complete(Unit); runtime.close(); withTimeout(5_000) { runtime.awaitClosed() }; pipe.close() }
    }
}
