package com.aicode.feature.plugin.runtime

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PluginBinaryStreamingTest {
    private val empty = JsonObject(emptyMap())
    private suspend fun connect(pipe: PluginBinaryPipe, channel: PluginBinaryChannel, window: Boolean = true) = kotlinx.coroutines.coroutineScope {
        val connecting = async { channel.connect() }
        pipe.authenticate(window)
        connecting.await()
    }
    private suspend fun failure(block: suspend () -> Unit): String = try { block(); error("Expected failure") }
        catch (error: PluginProcessException) { error.code }

    @Test(timeout = 20_000) fun negotiatedDownloadWithholdsCreditUntilConsumedAndKeepsHostCallbacksLiveAcrossManyWindows() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val entered = CompletableDeferred<Unit>()
        val consume = CompletableDeferred<Unit>()
        val received = mutableListOf<BinaryStreamChunk>()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", prepareRequest = { _, method, _ ->
            assertEquals("host.app.info", method)
            BinaryHostRequest({}, { BinaryResult(buildJsonObject { put("result", "host") }) })
        })
        try {
            connect(pipe, channel)
            val collecting = async {
                channel.openStream("backend.invoke").collect {
                    received.add(it)
                    if (received.size == 1) { entered.complete(Unit); consume.await() }
                }
            }
            val id = pipe.receive().streamId
            repeat(3) { index -> pipe.send(BinaryFrameType.STREAM_DATA, id, raw = ByteArray(64 * 1024) { index.toByte() }) }
            entered.await()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, buildJsonObject { put("method", "host.app.info") })
            val host = pipe.receive()
            assertEquals(BinaryFrameType.RESP, host.type)
            assertEquals(0x80000001u, host.streamId)
            assertEquals(JsonPrimitive("host"), PluginBinaryCodec.decodeMeta(host.meta)["result"])
            assertFalse(collecting.isCompleted)
            consume.complete(Unit)
            repeat(3) {
                val credit = pipe.receive()
                assertEquals(BinaryFrameType.WINDOW_UPDATE, credit.type)
                assertEquals(id, credit.streamId)
                assertEquals(JsonPrimitive(64 * 1024 + 16 + 2), PluginBinaryCodec.decodeMeta(credit.meta)["bytes"])
            }
            for (index in 3 until 24) {
                pipe.send(BinaryFrameType.STREAM_DATA, id, raw = ByteArray(64 * 1024) { index.toByte() })
                assertEquals(BinaryFrameType.WINDOW_UPDATE, pipe.receive().type)
            }
            pipe.send(BinaryFrameType.STREAM_END, id, buildJsonObject { put("result", "complete") })
            collecting.await()
            assertEquals(25, received.size)
            assertTrue(received.last().ended)
            assertEquals(JsonPrimitive("complete"), received.last().meta["result"])
            received.dropLast(1).forEachIndexed { index, chunk -> assertArrayEquals(ByteArray(64 * 1024) { index.toByte() }, chunk.payload) }
            assertTrue(channel.isConnected)
        } finally { consume.complete(Unit); channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun uploadRechecksItsInvocationAfterWaitingForCreditWithinOneEmission() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token")
        val valid = java.util.concurrent.atomic.AtomicBoolean(true)
        val chunk = PluginBinaryCodec.DEFAULT_CHUNK_BYTES
        try {
            connect(pipe, channel)
            val call = async { failure {
                channel.upload("backend.invoke", empty, flow { emit(ByteArray(4 * chunk)) }) {
                    if (!valid.get()) throw PluginProcessException("STALE", "invocation closed")
                }
            } }
            val id = pipe.receive().streamId
            repeat(3) { assertEquals(BinaryFrameType.STREAM_DATA, pipe.receive().type) }
            assertFalse(call.isCompleted)
            valid.set(false)
            pipe.send(BinaryFrameType.WINDOW_UPDATE, id, buildJsonObject {
                put("bytes", PluginBinaryCodec.streamFrameCost(0, chunk))
            })
            assertEquals("STALE", withTimeout(5_000) { call.await() })
            assertFalse(channel.isConnected)
        } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun uploadFlowCrossesWindowsAndDoesNotPullPastUnacknowledgedCredit() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token")
        val produced = AtomicInteger()
        try {
            connect(pipe, channel)
            val call = async {
                channel.upload("backend.invoke", empty, flow {
                    repeat(20) { index ->
                        emit(ByteArray(64 * 1024) { index.toByte() })
                        produced.incrementAndGet()
                    }
                })
            }
            val request = pipe.receive()
            assertEquals(JsonPrimitive(true), PluginBinaryCodec.decodeMeta(request.meta)["upload"])
            val first = (0..2).map { pipe.receive() }
            assertTrue(produced.get() <= 3)
            assertFalse(call.isCompleted)
            first.forEachIndexed { index, frame ->
                assertEquals(BinaryFrameType.STREAM_DATA, frame.type)
                assertArrayEquals(ByteArray(64 * 1024) { index.toByte() }, frame.payload)
                pipe.send(BinaryFrameType.WINDOW_UPDATE, request.streamId, buildJsonObject {
                    put("bytes", PluginBinaryCodec.streamFrameCost(frame.meta.size, frame.payload.size))
                })
            }
            for (index in 3 until 20) {
                val frame = pipe.receive()
                assertEquals(BinaryFrameType.STREAM_DATA, frame.type)
                assertArrayEquals(ByteArray(64 * 1024) { index.toByte() }, frame.payload)
                pipe.send(BinaryFrameType.WINDOW_UPDATE, request.streamId, buildJsonObject {
                    put("bytes", PluginBinaryCodec.streamFrameCost(frame.meta.size, frame.payload.size))
                })
            }
            assertEquals(BinaryFrameType.STREAM_END, pipe.receive().type)
            pipe.send(BinaryFrameType.RESP, request.streamId, buildJsonObject { put("written", 20 * 64 * 1024) })
            assertEquals(JsonPrimitive(20 * 64 * 1024), call.await().meta["written"])
            assertEquals(20, produced.get())
            assertTrue(channel.isConnected)
        } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun uploadCannotSucceedBeforeItsSourceFinishesAndCancellationClosesTheSource() = runBlocking<Unit> {
        for (cancel in listOf(false, true)) {
            val pipe = PluginBinaryPipe()
            val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token")
            val ended = CompletableDeferred<Unit>()
            try {
                connect(pipe, channel)
                val call = async {
                    failure {
                        channel.upload("backend.invoke", empty, flow {
                            try { emit(byteArrayOf(1)); CompletableDeferred<Unit>().await() }
                            finally { ended.complete(Unit) }
                        })
                    }
                }
                val request = pipe.receive()
                assertEquals(BinaryFrameType.STREAM_DATA, pipe.receive().type)
                if (cancel) call.cancelAndJoin() else {
                    pipe.send(BinaryFrameType.RESP, request.streamId, buildJsonObject { put("ok", true) })
                    assertEquals("PLUGIN_UPLOAD_INCOMPLETE", call.await())
                }
                withTimeout(5_000) { ended.await(); channel.awaitClosed() }
                assertFalse(channel.isConnected)
                assertTrue(pipe.clientClosed.get())
            } finally { channel.close(); pipe.close() }
        }
    }

    @Test(timeout = 20_000) fun unnegotiatedUploadDoesNotPullTheSourceOrSendARequest() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token")
        var pulled = false
        try {
            connect(pipe, channel, window = false)
            assertEquals("PLUGIN_IPC_UNAVAILABLE", failure { channel.upload("backend.invoke", empty, flow { pulled = true; emit(byteArrayOf(1)) }) })
            assertFalse(pulled)
            val next = async { channel.request("tool.invoke") }
            val frame = pipe.receive()
            assertEquals(BinaryFrameType.REQ, frame.type)
            assertEquals(JsonPrimitive("tool.invoke"), PluginBinaryCodec.decodeMeta(frame.meta)["method"])
            pipe.send(BinaryFrameType.RESP, frame.streamId, buildJsonObject { put("result", "unchanged") })
            assertEquals(JsonPrimitive("unchanged"), next.await().meta["result"])
        } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun streamingDoesNotBypassTheEightMiBOutputBudget() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val reason = CompletableDeferred<PluginProcessException>()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", onClosed = { reason.complete(it) })
        var consumed = 0
        try {
            connect(pipe, channel)
            val collecting = async {
                failure { channel.openStream("backend.invoke").collect { consumed += it.payload.size } }
            }
            val id = pipe.receive().streamId
            repeat(127) {
                pipe.send(BinaryFrameType.STREAM_DATA, id, raw = ByteArray(64 * 1024))
                assertEquals(BinaryFrameType.WINDOW_UPDATE, pipe.receive().type)
            }
            runCatching { pipe.send(BinaryFrameType.STREAM_DATA, id, raw = ByteArray(64 * 1024)) }
            assertEquals("PLUGIN_OUTPUT_LIMIT", withTimeout(5_000) { reason.await() }.code)
            assertEquals("PLUGIN_OUTPUT_LIMIT", collecting.await())
            assertEquals(127 * 64 * 1024, consumed)
            withTimeout(5_000) { channel.awaitClosed() }
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun aMissingIsolatedCancellationAcknowledgementFailsRemainingRequestsWithoutReplay() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val reason = CompletableDeferred<PluginProcessException>()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", retainCancelledRequest = { true },
            partialTimeoutMs = 150, onClosed = { reason.complete(it) })
        try {
            connect(pipe, channel)
            val cancelled = async { channel.request("first") }
            val first = pipe.receive()
            val remaining = async { failure { channel.request("second") } }
            val second = pipe.receive()
            assertNotEquals(first.streamId, second.streamId)
            cancelled.cancelAndJoin()
            val cancel = pipe.receive()
            assertEquals(BinaryFrameType.STREAM_END, cancel.type)
            assertEquals(first.streamId, cancel.streamId)
            assertEquals(JsonPrimitive(true), PluginBinaryCodec.decodeMeta(cancel.meta)["cancelled"])
            assertEquals("PLUGIN_CANCEL_UNKNOWN", withTimeout(5_000) { reason.await() }.code)
            assertEquals("PLUGIN_CANCEL_UNKNOWN", remaining.await())
            withTimeout(5_000) { channel.awaitClosed() }
            assertFalse(channel.isConnected)
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun aPartialFrameReleasesItsFirstByteAuthoritySnapshotExactlyOnce() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val captured = AtomicInteger()
        val released = AtomicInteger()
        val identity = Any()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", captureInvocation = {
            captured.incrementAndGet(); identity
        }, releaseInvocation = {
            if (it != null) { assertSame(identity, it); released.incrementAndGet() }
        }, partialTimeoutMs = 150)
        try {
            connect(pipe, channel)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { pipe.server.outputStream.write(byteArrayOf(0x41)) }
            withTimeout(5_000) { channel.awaitClosed() }
            assertEquals(1, captured.get())
            assertEquals(1, released.get())
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 20_000) fun inputBudgetStopsBeforeWritingAnOversizedInvocationAndCannotReplay() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token",
            inputBudget = PluginOutputBudget(256, "PLUGIN_INPUT_LIMIT"))
        try {
            connect(pipe, channel)
            assertEquals("PLUGIN_INPUT_LIMIT", failure { channel.request("backend.invoke", payload = ByteArray(1024)) })
            withTimeout(5_000) { channel.awaitClosed() }
            assertFalse(channel.isConnected)
            assertEquals("PLUGIN_INPUT_LIMIT", failure { channel.request("tool.invoke") })
        } finally { channel.close(); pipe.close() }
    }
}
