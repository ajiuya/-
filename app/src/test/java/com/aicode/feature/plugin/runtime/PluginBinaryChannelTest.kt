package com.aicode.feature.plugin.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PluginBinaryChannelTest {
    private fun channel(pipe: PluginBinaryPipe) = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token")
    private suspend fun connect(pipe: PluginBinaryPipe, channel: PluginBinaryChannel) = kotlinx.coroutines.coroutineScope {
        val connecting = async { channel.connect() }
        pipe.authenticate()
        connecting.await()
    }
    private suspend fun failure(block: suspend () -> Unit): String = try { block(); error("Expected failure") }
        catch (error: PluginProcessException) { error.code }

    @Test(timeout = 15_000) fun strictPongNeedsControlIdTrueBooleanAndNoRawPayload() = runBlocking<Unit> {
        for ((id, meta, raw) in listOf(
            Triple(0u, JsonObject(emptyMap()), byteArrayOf()),
            Triple(1u, buildJsonObject { put("ok", true) }, byteArrayOf()),
            Triple(0u, buildJsonObject { put("ok", "true") }, byteArrayOf()),
            Triple(0u, buildJsonObject { put("ok", false) }, byteArrayOf()),
            Triple(0u, buildJsonObject { put("ok", true) }, byteArrayOf(1)))) {
            val pipe = PluginBinaryPipe()
            val channel = channel(pipe)
            try {
                val result = async { failure { channel.connect() } }
                val ping = pipe.receive()
                assertEquals(BinaryFrameType.PING, ping.type)
                assertEquals(0u, ping.streamId)
                assertEquals(JsonPrimitive("fixture-token"), PluginBinaryCodec.decodeMeta(ping.meta)["token"])
                pipe.send(BinaryFrameType.PONG, id, meta, raw)
                assertEquals("PLUGIN_IPC_AUTH_FAILED", result.await())
                withTimeout(5_000) { channel.awaitClosed() }
                assertTrue(pipe.clientClosed.get())
                assertFalse(channel.isConnected)
            } finally { channel.close(); pipe.close() }
        }
    }

    @Test(timeout = 15_000) fun revocationWhileWaitingForAValidPongClosesTheConnectionBeforePublication() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val revoked = java.util.concurrent.atomic.AtomicBoolean()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", checkCurrent = {
            if (revoked.get()) throw PluginProcessException("PLUGIN_CONTEXT_REQUIRED", "Source revoked")
        })
        try {
            val result = async { failure { channel.connect() } }
            assertEquals(BinaryFrameType.PING, pipe.receive().type)
            revoked.set(true)
            pipe.send(BinaryFrameType.PONG, meta = buildJsonObject { put("ok", true) })
            assertEquals("PLUGIN_CONTEXT_REQUIRED", result.await())
            withTimeout(5_000) { channel.awaitClosed() }
            assertFalse(channel.isConnected)
            assertTrue(pipe.clientClosed.get())
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun requestsUseLowIdsAndParamsAndAggregateSdkJsonStreams() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = channel(pipe)
        try {
            connect(pipe, channel)
            val result = async { channel.request("tool.invoke", buildJsonObject { put("handler", "run") }) }
            val request = pipe.receive()
            assertTrue(request.streamId in 1u..0x7fffffffu)
            assertEquals(buildJsonObject { put("handler", "run") }, PluginBinaryCodec.decodeMeta(request.meta)["params"])
            pipe.send(BinaryFrameType.RESP, request.streamId, buildJsonObject { put("streamed", true); put("encoding", "json") })
            pipe.send(BinaryFrameType.STREAM_DATA, request.streamId, raw = "{\"text\":".toByteArray())
            pipe.send(BinaryFrameType.STREAM_END, request.streamId, buildJsonObject { put("ok", true) }, "\"done\"}".toByteArray())
            val response = result.await()
            assertEquals(JsonPrimitive("json"), response.meta["encoding"])
            assertArrayEquals("{\"text\":\"done\"}".toByteArray(), response.payload)
        } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 15_000) fun sdkAsyncIterableCanEndWithResultWithoutRespHeader() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = channel(pipe)
        try {
            connect(pipe, channel)
            val result = async { channel.request("tool.invoke") }
            val id = pipe.receive().streamId
            pipe.send(BinaryFrameType.STREAM_DATA, id, buildJsonObject { put("delta", "first") })
            pipe.send(BinaryFrameType.STREAM_END, id, buildJsonObject { put("result", 42); put("ok", true) })
            assertEquals(JsonPrimitive(42), result.await().meta["result"])
        } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 15_000) fun firstReqPinsAuthorityThroughStreamEndAndEventsUseNamePayload() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val first = Any()
        val later = Any()
        var current: Any = first
        val captured = CompletableDeferred<Unit>()
        val called = CompletableDeferred<Any?>()
        val event = CompletableDeferred<Pair<String, kotlinx.serialization.json.JsonElement>>()
        val releases = AtomicInteger()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", captureInvocation = { current },
            prepareRequest = { snapshot, method, params ->
                assertEquals("host.app.info", method)
                assertEquals(JsonObject(emptyMap()), params)
                captured.complete(Unit)
                BinaryHostRequest({}, { called.complete(snapshot); BinaryResult(buildJsonObject { put("result", "ok") }) }, { releases.incrementAndGet() })
            }, onEvent = { _, name, payload, _ -> event.complete(name to payload) })
        try {
            connect(pipe, channel)
            pipe.send(BinaryFrameType.REQ, 0x80000001u, buildJsonObject { put("method", "host.app.info"); put("params", JsonObject(emptyMap())); put("streamed", true) })
            withTimeout(5_000) { captured.await() }
            current = later
            pipe.send(BinaryFrameType.STREAM_END, 0x80000001u)
            assertSame(first, withTimeout(5_000) { called.await() })
            val answer = pipe.receive()
            assertEquals(0x80000001u, answer.streamId)
            assertEquals(BinaryFrameType.RESP, answer.type)
            pipe.send(BinaryFrameType.EVENT, meta = buildJsonObject { put("name", "progress"); put("payload", "value") })
            assertEquals("progress" to JsonPrimitive("value"), withTimeout(5_000) { event.await() })
        } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
        assertEquals(1, releases.get())
    }

    @Test(timeout = 15_000) fun aFragmentedReqCapturesAuthorityAtItsFirstByteBeforeTheRestOfTheHeaderArrives() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val original = Any()
        val later = Any()
        val current = java.util.concurrent.atomic.AtomicReference<Any>(original)
        val firstByte = CompletableDeferred<Unit>()
        val captured = CompletableDeferred<Any?>()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", captureInvocation = {
            current.get().also { firstByte.complete(Unit) }
        }, prepareRequest = { snapshot, _, _ ->
            BinaryHostRequest({}, { captured.complete(snapshot); BinaryResult(buildJsonObject { put("result", "ok") }) })
        })
        try {
            connect(pipe, channel)
            val encoded = java.io.ByteArrayOutputStream().also {
                PluginBinaryCodec.writeFrame(it, BinaryFrame(BinaryFrameType.REQ, 0x80000001u,
                    PluginBinaryCodec.encodeMeta(buildJsonObject { put("method", "host.app.info") })))
            }.toByteArray()
            withContext(Dispatchers.IO) { pipe.server.outputStream.write(encoded, 0, 1) }
            withTimeout(5_000) { firstByte.await() }
            current.set(later)
            withContext(Dispatchers.IO) { pipe.server.outputStream.write(encoded, 1, encoded.size - 1) }
            assertSame(original, withTimeout(5_000) { captured.await() })
            assertEquals(BinaryFrameType.RESP, pipe.receive().type)
        } finally { channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 15_000) fun duplicateAndWrongPartitionPeerIdsCloseBeforeSecondCallback() = runBlocking<Unit> {
        for (ids in listOf(listOf(1u), listOf(0x80000001u, 0x80000001u))) {
            val pipe = PluginBinaryPipe()
            val entered = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val releases = AtomicInteger()
            val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", prepareRequest = { _, _, _ ->
                calls.incrementAndGet(); entered.complete(Unit)
                BinaryHostRequest({}, { CompletableDeferred<BinaryResult>().await() }, { releases.incrementAndGet() })
            })
            try {
                connect(pipe, channel)
                pipe.send(BinaryFrameType.REQ, ids[0], buildJsonObject { put("method", "host.app.info") })
                if (ids.size > 1) {
                    entered.await()
                    pipe.send(BinaryFrameType.REQ, ids[1], buildJsonObject { put("method", "host.app.info") })
                }
                withTimeout(5_000) { channel.awaitClosed() }
                assertEquals(if (ids.size > 1) 1 else 0, calls.get())
                assertEquals(calls.get(), releases.get())
                assertTrue(pipe.clientClosed.get())
            } finally { channel.close(); pipe.close() }
        }
    }

    @Test(timeout = 15_000) fun inboundRequestsStopAtThirtyTwoAndReleaseEveryCapturedBudget() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val calls = AtomicInteger()
        val releases = AtomicInteger()
        val closed = CompletableDeferred<PluginProcessException>()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", prepareRequest = { _, _, _ ->
            calls.incrementAndGet()
            BinaryHostRequest({}, { CompletableDeferred<BinaryResult>().await() }, { releases.incrementAndGet() })
        }, onClosed = { closed.complete(it) })
        try {
            connect(pipe, channel)
            for (offset in 1u..33u) pipe.send(BinaryFrameType.REQ, 0x80000000u + offset, buildJsonObject { put("method", "host.app.info"); put("streamed", true) })
            assertEquals("PLUGIN_HOST_BUSY", withTimeout(5_000) { closed.await() }.code)
            withTimeout(5_000) { channel.awaitClosed() }
            assertEquals(32, calls.get())
            assertEquals(32, releases.get())
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun partialFrameDeadlineClosesBlockedReadAndDoesNotPublishARequest() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val closed = CompletableDeferred<PluginProcessException>()
        val calls = AtomicInteger()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", prepareRequest = { _, _, _ ->
            calls.incrementAndGet(); BinaryHostRequest({}, { BinaryResult() })
        }, partialTimeoutMs = 50L, onClosed = { closed.complete(it) })
        try {
            connect(pipe, channel)
            withContext(Dispatchers.IO) { pipe.server.outputStream.write(byteArrayOf(0x41)) }
            assertEquals("PLUGIN_IPC_TRUNCATED", withTimeout(5_000) { closed.await() }.code)
            withTimeout(5_000) { channel.awaitClosed() }
            assertEquals(0, calls.get())
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun closeDuringNonCancellableConnectDisposesTheLateConnectionWithoutPublishing() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val entered = CompletableDeferred<Unit>()
        val allow = CountDownLatch(1)
        val closed = AtomicInteger()
        val channel = PluginBinaryChannel(BinaryConnector {
            entered.complete(Unit)
            check(allow.await(5, TimeUnit.SECONDS))
            pipe.client
        }, "fixture-token", onClosed = { closed.incrementAndGet() })
        try {
            val connecting = async { runCatching { channel.connect() } }
            entered.await()
            channel.close()
            assertEquals(0, closed.get())
            allow.countDown()
            assertTrue(connecting.await().isFailure)
            withTimeout(5_000) { channel.awaitClosed() }
            assertTrue(pipe.clientClosed.get())
            assertFalse(channel.isConnected)
            assertEquals(1, closed.get())
        } finally { allow.countDown(); channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun openStreamDeliversBeforeEndAndEventsUseTheSameWireShapeBothWays() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = channel(pipe)
        val first = CompletableDeferred<BinaryStreamChunk>()
        val allow = CompletableDeferred<Unit>()
        val chunks = mutableListOf<BinaryStreamChunk>()
        try {
            connect(pipe, channel)
            channel.sendEvent("hello", JsonPrimitive("payload"), byteArrayOf(7))
            val event = pipe.receive()
            assertEquals(BinaryFrameType.EVENT, event.type)
            assertEquals(0u, event.streamId)
            assertEquals(buildJsonObject { put("name", "hello"); put("payload", "payload") }, PluginBinaryCodec.decodeMeta(event.meta))
            assertArrayEquals(byteArrayOf(7), event.payload)
            val collecting = async {
                channel.openStream("tool.invoke").collect { chunk ->
                    chunks.add(chunk)
                    if (chunks.size == 1) { first.complete(chunk); allow.await() }
                }
            }
            val id = pipe.receive().streamId
            pipe.send(BinaryFrameType.STREAM_DATA, id, raw = "first".toByteArray())
            val early = withTimeout(5_000) { first.await() }
            assertFalse(early.ended)
            assertArrayEquals("first".toByteArray(), early.payload)
            assertFalse(collecting.isCompleted)
            pipe.send(BinaryFrameType.STREAM_DATA, id, raw = "second".toByteArray())
            pipe.send(BinaryFrameType.STREAM_END, id, buildJsonObject { put("result", "done") })
            allow.complete(Unit)
            collecting.await()
            assertEquals(3, chunks.size)
            assertTrue(chunks.last().ended)
            assertEquals(JsonPrimitive("done"), chunks.last().meta["result"])
        } finally { allow.complete(Unit); channel.close(); withTimeout(5_000) { channel.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 15_000) fun slowStreamAwaitingAnotherChannelRequestGetsExplicitBackpressureWithoutAReadLoopDeadlock() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val reason = CompletableDeferred<PluginProcessException>()
        val channel = PluginBinaryChannel(BinaryConnector { pipe.client }, "fixture-token", onClosed = { reason.complete(it) })
        val nested = CompletableDeferred<Result<BinaryResult>>()
        try {
            connect(pipe, channel)
            val collecting = async {
                runCatching {
                    channel.openStream("stream", timeoutMs = 10_000).collect {
                        if (!nested.isCompleted) nested.complete(runCatching { channel.request("nested", timeoutMs = 10_000) })
                    }
                }
            }
            val streamId = pipe.receive().streamId
            pipe.send(BinaryFrameType.STREAM_DATA, streamId, raw = byteArrayOf(1))
            val nestedId = pipe.receive().streamId
            assertNotEquals(streamId, nestedId)
            withContext(Dispatchers.IO) {
                val encoded = java.io.ByteArrayOutputStream().also { output ->
                    repeat(33) { PluginBinaryCodec.writeFrame(output, BinaryFrame(BinaryFrameType.STREAM_DATA, streamId, payload = byteArrayOf(2))) }
                    PluginBinaryCodec.writeFrame(output, BinaryFrame(BinaryFrameType.RESP, nestedId,
                        PluginBinaryCodec.encodeMeta(buildJsonObject { put("result", "nested") })))
                }.toByteArray()
                pipe.server.outputStream.write(encoded)
            }
            assertEquals("PLUGIN_STREAM_BACKPRESSURE", withTimeout(2_000) { reason.await() }.code)
            val error = withTimeout(2_000) { nested.await() }.exceptionOrNull()
            assertEquals("PLUGIN_STREAM_BACKPRESSURE", (error as PluginProcessException).code)
            assertTrue(withTimeout(2_000) { collecting.await() }.isFailure)
            withTimeout(2_000) { channel.awaitClosed() }
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun outboundPendingRequestsAreBoundedAndOverflowDoesNotWriteAThirtyThirdRequest() = runBlocking<Unit> {
        val pipe = PluginBinaryPipe()
        val channel = channel(pipe)
        val calls = mutableListOf<kotlinx.coroutines.Deferred<Result<BinaryResult>>>()
        try {
            connect(pipe, channel)
            repeat(32) {
                calls.add(async { runCatching { channel.request("tool.invoke") } })
                assertEquals(BinaryFrameType.REQ, pipe.receive().type)
            }
            assertEquals("PLUGIN_BUSY", failure { channel.request("tool.invoke") })
            assertTrue(channel.isConnected)
            channel.close()
            calls.forEach { assertTrue(it.await().isFailure) }
            withTimeout(5_000) { channel.awaitClosed() }
        } finally { channel.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun cancellationAndTimeoutCloseTheChannelAndAllPendingRequests() = runBlocking<Unit> {
        for (cancel in listOf(false, true)) {
            val pipe = PluginBinaryPipe()
            val channel = channel(pipe)
            try {
                connect(pipe, channel)
                val call = async { runCatching { channel.request("tool.invoke", timeoutMs = if (cancel) 5_000 else 100) } }
                pipe.receive()
                if (cancel) call.cancelAndJoin() else {
                    assertEquals("PLUGIN_TIMEOUT", (call.await().exceptionOrNull() as PluginProcessException).code)
                }
                withTimeout(5_000) { channel.awaitClosed() }
                assertFalse(channel.isConnected)
                assertTrue(pipe.clientClosed.get())
            } finally { channel.close(); pipe.close() }
        }
    }
}
