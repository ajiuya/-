package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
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
import org.junit.Test

class PluginResidentTimeoutTest {
    private val empty = JsonObject(emptyMap())
    private val context = PluginRuntimeContext("/workspace", "session", "first") {}
    private val peer = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", "peer"); put("method", "host.app.info"); put("params", empty)
    }
    private val binaryPeer = buildJsonObject { put("method", "host.app.info") }
    private fun result(value: String) = buildJsonObject { put("result", value) }
    private fun response(message: JsonObject) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", message.getValue("id")); put("result", "late")
    }

    private suspend fun call(transport: PluginProcessTransport, source: PluginRuntimeContext = context,
        timeoutMs: Long = 5_000, host: suspend (String, JsonObject) -> JsonElement = { _, _ -> empty }) =
        transport.request("tool.invoke", empty, source, host, timeoutMs)

    private suspend fun failure(block: suspend () -> Unit): PluginProcessException = try {
        block(); error("Expected plugin failure")
    } catch (error: PluginProcessException) { error }

    private class RecordedPipe(val pipe: PluginBinaryPipe = PluginBinaryPipe()) {
        private val written = ByteArrayOutputStream()
        private val client = object : BinarySocketConnection by pipe.client {
            override val outputStream = object : OutputStream() {
                override fun write(value: Int) { written.write(value); pipe.client.outputStream.write(value) }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    written.write(bytes, offset, length)
                    pipe.client.outputStream.write(bytes, offset, length)
                }
                override fun flush() = pipe.client.outputStream.flush()
            }
        }
        fun config() = PluginIpcConfig(pipe.config().containerSocketPath, "fixture-token", BinaryConnector { client })
        fun assertNoHostWrites() {
            val input = written.toByteArray().inputStream()
            while (true) {
                val frame = PluginBinaryCodec.readFrame(input) ?: break
                assertTrue(frame.streamId <= 0x7fffffffu)
            }
        }
    }

    @Test(timeout = 15_000) fun lateNdjsonCallbackCannotUseAnotherInvocationEvenAfterItsOwnResponse() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process }, resident = true)
        val calls = AtomicInteger()
        val next = PluginRuntimeContext("/workspace", "session", "next") {}
            .withBackgroundAuthority(context.authorityIdentity).withIdleCallbacks()
        try {
            val slow = async { failure { call(transport, timeoutMs = 750) { _, _ -> calls.incrementAndGet(); empty } } }
            val first = process.message()
            assertTrue(slow.await() is IsolatedPluginTimeout)
            process.send(response(first))
            val current = async { failure { call(transport, next) { _, _ -> calls.incrementAndGet(); empty } } }
            assertNotEquals(first["id"], process.message()["id"])
            process.send(peer)
            assertEquals("PLUGIN_CONTEXT_REQUIRED", current.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertEquals(0, calls.get())
            assertTrue(process.messages.tryReceive().isFailure)
            assertFalse(process.isAlive)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }

    @Test(timeout = 15_000) fun lateNdjsonIdsAreSingleUseAndMalformedResponsesAreNotIgnored() = runBlocking<Unit> {
        for (duplicate in listOf(false, true)) {
            val process = PluginFakeProcess()
            val transport = PluginProcessTransport({ process }, resident = true)
            try {
                val slow = async { failure { call(transport, timeoutMs = 500) } }
                val first = process.message()
                assertTrue(slow.await() is IsolatedPluginTimeout)
                val next = async { failure { call(transport) } }
                process.message()
                if (duplicate) process.send(response(first))
                process.send(if (duplicate) response(first) else buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", first.getValue("id"))
                })
                assertEquals("PLUGIN_RPC_INVALID", next.await().code)
                withTimeout(5_000) { transport.awaitClosed() }
                assertFalse(process.isAlive)
            } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
        }
    }

    @Test(timeout = 20_000) fun inFlightCallbackForcesClosureAndReleasesHostBudgetWithoutReplyOnEitherWire() = runBlocking<Unit> {
        for (binary in listOf(false, true)) {
            val recorded = if (binary) RecordedPipe() else null
            val pipe = recorded?.pipe
            val delegate = PluginFakeProcess()
            val process = PluginCleanupProcess(delegate, LocalRuntimeCleanup.UNKNOWN)
            val budget = PluginRequestBudget(1)
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val transport = PluginProcessTransport({ process }, ipcConfig = recorded?.config(), resident = true, hostBudget = budget)
            try {
                pipe?.announce(delegate)
                val slow = async { failure { call(transport, timeoutMs = 1_500) { _, _ ->
                    entered.complete(Unit)
                    try { CompletableDeferred<JsonElement>().await() } finally { cancelled.complete(Unit) }
                } } }
                if (pipe == null) {
                    delegate.message()
                    delegate.send(peer)
                } else {
                    pipe.authenticate()
                    pipe.receive()
                    pipe.send(BinaryFrameType.REQ, 0x80000001u, binaryPeer)
                }
                withTimeout(5_000) { entered.await() }
                assertFalse(budget.acquire())
                val timeout = slow.await()
                assertEquals("PLUGIN_TIMEOUT", timeout.code)
                assertFalse(timeout is IsolatedPluginTimeout)
                withTimeout(5_000) { cancelled.await() }
                assertEquals(LocalRuntimeCleanup.UNKNOWN, withTimeout(5_000) { transport.awaitClosed() })
                assertFalse(process.isAlive)
                assertTrue(budget.acquire()); budget.release()
                assertTrue(delegate.messages.tryReceive().isFailure)
                recorded?.assertNoHostWrites()
            } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe?.close() }
        }
    }

    @Test(timeout = 15_000) fun binaryTimeoutDrainsOnlyItsOwnStreamAndKeepsConcurrentAndSubsequentRequests() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config(), resident = true)
        try {
            pipe.announce(process)
            val slow = async { failure { call(transport, timeoutMs = 1_000) } }
            pipe.authenticate()
            val first = pipe.receive()
            val concurrent = async { call(transport) }
            val second = pipe.receive()
            assertTrue(slow.await() is IsolatedPluginTimeout)
            val cancel = pipe.receive()
            assertEquals(BinaryFrameType.STREAM_END, cancel.type)
            assertEquals(first.streamId, cancel.streamId)
            assertEquals(JsonPrimitive(true), PluginBinaryCodec.decodeMeta(cancel.meta)["cancelled"])
            val next = async { call(transport) }
            val third = pipe.receive()
            assertEquals(3, setOf(first.streamId, second.streamId, third.streamId).size)
            pipe.send(BinaryFrameType.RESP, first.streamId, buildJsonObject { put("streamed", true) })
            pipe.send(BinaryFrameType.RESP, third.streamId, result("third"))
            pipe.send(BinaryFrameType.STREAM_DATA, first.streamId, raw = byteArrayOf(5))
            pipe.send(BinaryFrameType.STREAM_END, first.streamId, result("late"))
            pipe.send(BinaryFrameType.RESP, second.streamId, result("second"))
            assertEquals(JsonPrimitive("third"), next.await())
            assertEquals(JsonPrimitive("second"), concurrent.await())
            assertTrue(process.isAlive)
            assertFalse(transport.isClosed)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
        assertTrue(pipe.clientClosed.get())
        assertFalse(process.isAlive)
    }

    @Test(timeout = 15_000) fun partialUploadDeadlineIsNotAnIsolatedTimeout() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config(), resident = true)
        val stopped = CompletableDeferred<Unit>()
        try {
            pipe.announce(process)
            val upload = async { failure {
                transport.uploadBinary("backend.invoke", empty, context, { _, _ -> empty }, 1_500, flow {
                    try {
                        emit(byteArrayOf(1, 2, 3))
                        awaitCancellation() // No STREAM_END was written.
                    } finally { stopped.complete(Unit) }
                })
            } }
            pipe.authenticate(window = true)
            val header = pipe.receive()
            assertEquals(BinaryFrameType.REQ, header.type)
            val chunk = pipe.receive()
            assertEquals(header.streamId, chunk.streamId)
            assertEquals(BinaryFrameType.STREAM_DATA, chunk.type)
            val error = upload.await()
            assertEquals("PLUGIN_TIMEOUT", error.code)
            assertFalse(error is IsolatedPluginTimeout)
            withTimeout(5_000) { stopped.await(); transport.awaitClosed() }
            assertTrue(pipe.clientClosed.get())
            assertFalse(process.isAlive)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 15_000) fun binaryCancelAckDoesNotRestoreHostCallbacksOrAllowAnErrorReply() = runBlocking<Unit> {
        val recorded = RecordedPipe()
        val pipe = recorded.pipe
        val process = PluginFakeProcess()
        val calls = AtomicInteger()
        val transport = PluginProcessTransport({ process }, ipcConfig = recorded.config(), resident = true)
        try {
            pipe.announce(process)
            val slow = async { failure {
                transport.requestStream("backend.invoke", empty, context, { _, _ -> calls.incrementAndGet(); empty }, 1_000).collect { }
            } }
            pipe.authenticate()
            val first = pipe.receive()
            assertTrue(slow.await() is IsolatedPluginTimeout)
            assertEquals(first.streamId, pipe.receive().streamId)
            pipe.send(BinaryFrameType.STREAM_END, first.streamId, buildJsonObject { put("cancelled", true) })
            val next = async { failure { call(transport) { _, _ -> calls.incrementAndGet(); empty } } }
            val second = pipe.receive()
            assertNotEquals(first.streamId, second.streamId)
            pipe.send(BinaryFrameType.REQ, 0x80000001u, binaryPeer)
            assertEquals("PLUGIN_CONTEXT_REQUIRED", next.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertEquals(0, calls.get())
            recorded.assertNoHostWrites()
            assertTrue(pipe.clientClosed.get())
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun exhaustedWindowAllowsOnlyTheExactCancelAcknowledgementWhileDraining() = runBlocking<Unit> {
        for (extraResult in listOf(false, true)) {
            val pipe = PluginBinaryPipe()
            val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", retainTimedOutRequest = { true })
            try {
                val connect = async { channel.connect() }
                pipe.authenticate(window = true)
                connect.await()
                val slow = async { failure {
                    channel.openStream("slow", timeoutMs = 2_000).collect { awaitCancellation() }
                } }
                val stream = pipe.receive().streamId
                val sibling = async { runCatching { channel.request("other", timeoutMs = 6_000) } }
                val other = pipe.receive().streamId
                repeat(PluginBinaryCodec.STREAM_WINDOW_BYTES / PluginBinaryCodec.MIN_STREAM_FRAME_COST) {
                    pipe.send(BinaryFrameType.STREAM_DATA, stream, raw = byteArrayOf(1))
                }
                pipe.send(BinaryFrameType.PING)
                assertEquals(BinaryFrameType.PONG, pipe.receive().type)
                assertTrue(slow.await() is IsolatedPluginTimeout)
                val cancel = pipe.receive()
                assertEquals(BinaryFrameType.STREAM_END, cancel.type)
                assertEquals(stream, cancel.streamId)
                pipe.send(BinaryFrameType.STREAM_END, stream, buildJsonObject {
                    put("cancelled", true)
                    if (extraResult) put("result", "unexpected")
                })
                if (extraResult) {
                    assertEquals("PLUGIN_STREAM_BACKPRESSURE", (sibling.await().exceptionOrNull() as PluginProcessException).code)
                } else {
                    pipe.send(BinaryFrameType.RESP, other, result("other"))
                    assertEquals(JsonPrimitive("other"), sibling.await().getOrThrow().meta["result"])
                    assertTrue(channel.isConnected)
                }
            } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
        }
    }

    @Test(timeout = 15_000) fun binaryTimeoutDrainHasADeadlineAndRejectsMalformedFrames() = runBlocking<Unit> {
        for (malformed in listOf(false, true)) {
            val pipe = PluginBinaryPipe()
            val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token",
                retainTimedOutRequest = { true }, partialTimeoutMs = 750)
            try {
                val connect = async { channel.connect() }
                pipe.authenticate()
                connect.await()
                val slow = async { failure { channel.request("slow", timeoutMs = 500) } }
                val first = pipe.receive()
                val next = async { failure { channel.request("next", timeoutMs = 5_000) } }
                pipe.receive()
                assertTrue(slow.await() is IsolatedPluginTimeout)
                assertEquals(first.streamId, pipe.receive().streamId)
                if (malformed) pipe.send(BinaryFrameType.ERR, first.streamId, raw = byteArrayOf(1))
                assertEquals(if (malformed) "PLUGIN_IPC_INVALID" else "PLUGIN_CANCEL_UNKNOWN", next.await().code)
                withTimeout(5_000) { channel.awaitClosed() }
                assertTrue(pipe.clientClosed.get())
            } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
        }
    }

    @Test(timeout = 15_000) fun outerTimeoutAndRevocationDoNotBecomeAnIsolatedDeadline() = runBlocking<Unit> {
        for (revoke in listOf(false, true)) {
            val process = PluginFakeProcess()
            val valid = AtomicBoolean(true)
            val source = context.guarded { if (!valid.get()) throw PluginProcessException("REVOKED", "Source revoked") }
            val transport = PluginProcessTransport({ process }, resident = true)
            try {
                val slow = async { runCatching {
                    if (revoke) call(transport, source, 750) else withTimeout(750) { call(transport, source) }
                } }
                process.message()
                if (revoke) valid.set(false)
                val error = slow.await().exceptionOrNull()
                if (revoke) assertEquals("REVOKED", (error as PluginProcessException).code)
                else assertTrue(error is TimeoutCancellationException)
                withTimeout(5_000) { transport.awaitClosed() }
                assertFalse(process.isAlive)
            } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
        }
    }

    @Test(timeout = 15_000) fun cancellingResidentBinaryRequestFailsClosedEvenWithConcurrentWork() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config(), resident = true)
        try {
            pipe.announce(process)
            val slow = async { call(transport) }
            pipe.authenticate()
            pipe.receive()
            val sibling = async { runCatching { call(transport) } }
            pipe.receive()
            slow.cancelAndJoin()
            assertTrue(sibling.await().isFailure)
            withTimeout(5_000) { transport.awaitClosed() }
            assertTrue(pipe.clientClosed.get())
            assertFalse(process.isAlive)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }
}
