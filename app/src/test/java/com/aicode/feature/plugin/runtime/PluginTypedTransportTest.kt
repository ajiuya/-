package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PluginTypedTransportTest {
    private val empty = JsonObject(emptyMap())
    private fun context() = PluginRuntimeContext("/workspace", "session", "invocation") {}
    private suspend fun failure(block: suspend () -> Unit): String = try { block(); error("Expected failure") }
        catch (error: PluginProcessException) { error.code }

    @Test(timeout = 20_000) fun typedBinaryKeepsRawBytesLargerThanJsonLimitAndTheJsonEntryStillRejectsRawResults() = runBlocking<Unit> {
        for (typed in listOf(false, true)) {
            val process = PluginFakeProcess()
            val pipe = PluginBinaryPipe()
            val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
            val payload = byteArrayOf(0, -1, -128, 10)
            try {
                pipe.announce(process)
                if (typed) {
                    val result = async { transport.requestBinary("backend.invoke", empty, context(), { _, _ -> empty }, 5_000, payload) }
                    pipe.authenticate()
                    val request = pipe.receive()
                    assertArrayEquals(payload, request.payload)
                    val raw = ByteArray(1024 * 1024 + 17) { (it % 256).toByte() }
                    pipe.send(BinaryFrameType.RESP, request.streamId, buildJsonObject { put("mediaType", "application/octet-stream") }, raw)
                    val response = result.await()
                    assertArrayEquals(raw, response.payload)
                    assertEquals(JsonPrimitive("application/octet-stream"), response.meta["mediaType"])
                } else {
                    val result = async { failure { transport.request("tool.invoke", empty, context(), { _, _ -> empty }, 5_000) } }
                    pipe.authenticate()
                    val request = pipe.receive()
                    pipe.send(BinaryFrameType.RESP, request.streamId, raw = payload)
                    assertEquals("BINARY_PAYLOAD_UNSUPPORTED", result.await())
                }
                assertTrue(process.messages.tryReceive().isFailure)
            } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
        }
    }

    @Test(timeout = 20_000) fun wireEofDoesNotReleaseInvocationUntilConsumerReturnsAndHostCallbacksStayCaptured() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        val first = CompletableDeferred<Unit>()
        val consume = CompletableDeferred<Unit>()
        var calls = 0
        val chunks = mutableListOf<BinaryStreamChunk>()
        try {
            pipe.announce(process)
            val stream = transport.requestStream("workflow.invoke", empty, context(), { method, _ ->
                assertEquals("host.workflow.emit", method)
                calls++
                JsonPrimitive("captured")
            }, 5_000)
            assertTrue(process.messages.tryReceive().isFailure)
            val collecting = async {
                stream.collect {
                    chunks.add(it)
                    if (chunks.size == 1) { first.complete(Unit); consume.await() }
                }
            }
            pipe.authenticate()
            val request = pipe.receive()
            pipe.send(BinaryFrameType.STREAM_DATA, request.streamId, buildJsonObject { put("type", "delta") }, byteArrayOf(-1))
            first.await()
            pipe.send(BinaryFrameType.STREAM_END, request.streamId, buildJsonObject { put("result", "done") })
            pipe.send(BinaryFrameType.REQ, 0x80000001u, buildJsonObject { put("method", "host.workflow.emit") })
            val callback = pipe.receive()
            assertEquals(0x80000001u, callback.streamId)
            assertEquals(JsonPrimitive("captured"), PluginBinaryCodec.decodeMeta(callback.meta)["result"])
            assertEquals(1, calls)
            assertFalse(collecting.isCompleted)
            consume.complete(Unit)
            collecting.await()
            assertEquals(2, chunks.size)
            assertTrue(chunks.last().ended)
            assertArrayEquals(byteArrayOf(-1), chunks.first().payload)
        } finally { consume.complete(Unit); transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 20_000) fun cancellingAnUnconsumedTerminalChunkKeepsUnknownProcessCleanupUnknown() = runBlocking<Unit> {
        val delegate = PluginFakeProcess()
        val process = PluginCleanupProcess(delegate, LocalRuntimeCleanup.UNKNOWN)
        val pipe = PluginBinaryPipe()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        val terminal = CompletableDeferred<Unit>()
        try {
            pipe.announce(delegate)
            val collecting = async {
                transport.requestStream("backend.invoke", empty, context(), { _, _ -> empty }, 5_000).collect {
                    if (it.ended) { terminal.complete(Unit); CompletableDeferred<Unit>().await() }
                }
            }
            pipe.authenticate()
            val request = pipe.receive()
            pipe.send(BinaryFrameType.STREAM_END, request.streamId, buildJsonObject { put("ok", true) })
            terminal.await()
            collecting.cancelAndJoin()
            assertEquals(LocalRuntimeCleanup.UNKNOWN, withTimeout(5_000) { transport.awaitClosed() })
            assertTrue(transport.isClosed)
            assertTrue(delegate.messages.tryReceive().isFailure)
        } finally { transport.close(); pipe.close() }
    }

    @Test(timeout = 20_000) fun typedCallsWithoutNegotiationNeverSendJsonOrBase64AndDeliveredCallsNeverReplayAfterDisconnect() = runBlocking<Unit> {
        val legacy = PluginFakeProcess()
        var starts = 0
        val legacyTransport = PluginProcessTransport({ starts++; legacy })
        val authority = context()
        try {
            val proof = runCatching {
                legacyTransport.requestBinary("backend.invoke", empty, authority, { _, _ -> empty }, 5_000, byteArrayOf(-1))
            }.exceptionOrNull()
            assertTrue(proof is PluginRequestNotSentException)
            assertFalse(legacyTransport.isClosed)
            assertTrue(legacy.messages.tryReceive().isFailure)
            val fallback = async { legacyTransport.request("workflow.invoke", empty, authority, { _, _ -> empty }, 5_000) }
            val request = legacy.message()
            legacy.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", request.getValue("id")); put("result", "stdio") })
            assertEquals(JsonPrimitive("stdio"), fallback.await())
            assertEquals(1, starts)
        } finally { legacyTransport.close(); withTimeout(5_000) { legacyTransport.awaitClosed() } }
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        try {
            pipe.announce(process)
            val call = async { failure { transport.requestBinary("backend.invoke", empty, context(), { _, _ -> empty }, 5_000) } }
            pipe.authenticate()
            assertEquals(BinaryFrameType.REQ, pipe.receive().type)
            pipe.server.close()
            assertEquals("PLUGIN_EXITED", call.await())
            assertEquals(LocalRuntimeCleanup.VERIFIED, withTimeout(5_000) { transport.awaitClosed() })
            assertTrue(process.messages.tryReceive().isFailure)
        } finally { transport.close(); pipe.close() }
    }
}
