package com.aicode.feature.plugin.runtime

import com.aicode.feature.agent.domain.container.ContainerNotInitializedException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PluginProcessTransportTest {
    private val empty = JsonObject(emptyMap())
    private fun context(session: String = "one", check: () -> Unit = {}) = PluginRuntimeContext("/workspace", session, "invocation", check)
    private fun response(id: JsonElement, result: JsonElement = JsonPrimitive("done")) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("result", result)
    }
    private fun peer(id: String = "host-1") = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("method", "fs.readText"); put("params", empty)
    }
    private suspend fun request(transport: PluginProcessTransport, context: PluginRuntimeContext = context(), timeout: Long = 5_000,
        host: suspend (String, JsonObject) -> JsonElement = { _, _ -> JsonPrimitive("host") }): JsonElement =
        transport.request("tool.invoke", empty, context, host, timeout)
    private suspend fun failure(block: suspend () -> Unit): PluginProcessException = try { block(); error("failure expected") }
        catch (error: PluginProcessException) { error }

    @Test(timeout = 15_000) fun missingContainerAtStartupKeepsItsCodeAndNeverRetriesOrPublishesReady() = runBlocking<Unit> {
        var starts = 0
        val closed = AtomicInteger()
        val transport = PluginProcessTransport({
            starts++
            throw ContainerNotInitializedException()
        }, onClosed = { closed.incrementAndGet() })
        try {
            assertEquals("CONTAINER_NOT_INITIALIZED", failure { request(transport) }.code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertTrue(transport.isClosed)
            assertEquals("CONTAINER_NOT_INITIALIZED", failure { request(transport) }.code)
            assertEquals(1, starts)
            assertEquals(1, closed.get())
        } finally { transport.close() }
    }

    @Test(timeout = 15_000) fun startupCancellationRemainsCancellationAndDisposesAnAcquiredProcess() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        var checks = 0
        val transport = PluginProcessTransport({ process }, checkStart = {
            if (++checks == 2) throw CancellationException("Startup source changed")
        })
        try {
            try { request(transport); fail("Expected startup cancellation") }
            catch (_: CancellationException) { }
            withTimeout(5_000) { transport.awaitClosed() }
            assertEquals(2, checks)
            assertFalse(process.isAlive)
            assertTrue(process.stdinClosed.get())
            assertTrue(process.outputClosed.get())
            assertTrue(process.errorClosed.get())
            assertEquals("PLUGIN_CANCELLED", failure { request(transport) }.code)
        } finally { transport.close() }
    }

    @Test(timeout = 15_000) fun cancellationThrownByTheFactoryIsNeverAPluginStartFailure() = runBlocking<Unit> {
        val transport = PluginProcessTransport({ throw CancellationException("Factory cancelled") })
        try {
            try { request(transport); fail("Expected factory cancellation") }
            catch (_: CancellationException) { }
            withTimeout(5_000) { transport.awaitClosed() }
            assertEquals("PLUGIN_CANCELLED", failure { request(transport) }.code)
        } finally { transport.close() }
    }

    @Test(timeout = 15_000) fun ordinaryStartupAndMissingInterpreterErrorsAreNotMissingContainers() = runBlocking<Unit> {
        for ((error, expected) in listOf(
            IOException("SSH network unavailable") to "PLUGIN_START_FAILED",
            IllegalStateException("CHROOT instance is invalid") to "PLUGIN_START_FAILED",
            PluginProcessException("PLUGIN_RUNTIME_MISSING", "python is missing") to "PLUGIN_RUNTIME_MISSING",
            PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", "Runtime unavailable") to "PLUGIN_RUNTIME_UNAVAILABLE"
        )) {
            val transport = PluginProcessTransport({ throw error })
            try { assertEquals(expected, failure { request(transport) }.code) }
            finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
        }
    }

    @Test(timeout = 15_000) fun launcherStatusIsConsumedBeforeSendingAndIsCancellable() = runBlocking<Unit> {
        for (cancel in listOf(true, false)) {
            val process = PluginFakeProcess()
            val reading = CompletableDeferred<Unit>()
            val transport = PluginProcessTransport({ process }, verifyLauncher = { stdout ->
                reading.complete(Unit)
                if (stdout.read() != 'R'.code) throw PluginProcessException("PLUGIN_RUNTIME_MISSING", "not found")
            })
            try {
                val call = async { failure { request(transport) } }
                reading.await()
                assertTrue(process.messages.tryReceive().isFailure)
                if (cancel) call.cancelAndJoin() else {
                    process.raw(byteArrayOf('M'.code.toByte()))
                    assertEquals("PLUGIN_RUNTIME_MISSING", call.await().code)
                }
                withTimeout(5_000) { transport.awaitClosed() }
                assertFalse(process.isAlive)
                assertTrue(process.messages.tryReceive().isFailure)
            } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
        }
    }

    @Test(timeout = 15_000) fun programExit127AndPeerErrorsAreNotLauncherEvidence() = runBlocking<Unit> {
        for (remote in listOf(false, true)) {
            val process = PluginFakeProcess()
            val transport = PluginProcessTransport({ process })
            try {
                val call = async { failure { request(transport) } }
                val message = process.message()
                if (remote) process.send(buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", message.getValue("id"))
                    put("error", buildJsonObject { put("code", "PLUGIN_RUNTIME_MISSING") })
                }) else process.exit(127)
                assertEquals(if (remote) "PLUGIN_ERROR" else "PLUGIN_EXITED", call.await().code)
                assertTrue(process.messages.tryReceive().isFailure)
            } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
        }
    }

    @Test(timeout = 15_000) fun missingContainerSurvivesReverseHostJsonAndPluginErrorRoundTrip() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        try {
            val call = async { failure { request(transport, host = { _, _ ->
                throw ContainerNotInitializedException("/private/rootfs is missing")
            }) } }
            val outbound = process.message()
            process.send(peer())
            val answer = process.message()
            val error = answer.getValue("error") as JsonObject
            assertEquals(JsonPrimitive("CONTAINER_NOT_INITIALIZED"), error["code"])
            assertEquals(JsonPrimitive("Plugin host request failed"), error["message"])
            assertFalse(answer.toString().contains("/private/rootfs"))
            process.send(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", outbound.getValue("id")); put("error", error)
            })
            assertEquals("CONTAINER_NOT_INITIALIZED", call.await().code)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }

    @Test(timeout = 15_000) fun reverseHostCancellationClosesAuthorityWithoutAMissingContainerReply() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        try {
            val call = async { failure { request(transport, host = { _, _ -> throw CancellationException("Host source changed") }) } }
            process.message()
            process.send(peer())
            assertEquals("PLUGIN_CONTEXT_REQUIRED", call.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertTrue(process.messages.tryReceive().isFailure)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }

    @Test(timeout = 15_000) fun requestAndResponseUseStrictNdjsonWithoutExecutingScripts() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        try {
            val call = async { request(transport) }
            val outbound = process.message()
            assertEquals(JsonPrimitive("tool.invoke"), outbound["method"])
            process.send(response(requireNotNull(outbound["id"])))
            assertEquals(JsonPrimitive("done"), call.await())
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
        assertFalse(process.isAlive)
        assertTrue(process.stdinClosed.get())
    }
    @Test(timeout = 15_000) fun reverseHostRequestUsesCapturedAuthorityAndRepliesBeforeResult() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        val called = AtomicInteger()
        try {
            val call = async { request(transport, host = { method, _ ->
                assertEquals("fs.readText", method); called.incrementAndGet(); JsonPrimitive("native answer")
            }) }
            val outbound = process.message()
            process.send(peer())
            val answer = process.message()
            assertEquals(JsonPrimitive("host-1"), answer["id"])
            assertEquals(JsonPrimitive("native answer"), answer["result"])
            process.send(response(requireNotNull(outbound["id"])))
            call.await()
            assertEquals(1, called.get())
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }
    @Test(timeout = 15_000) fun nativeHostErrorReturnsTypedCodeButNeverMessageOrPath() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        try {
            val call = async { request(transport, host = { _, _ -> throw PluginHostException("SYSTEM_DENIED", "/private/secret-path must not escape") }) }
            val outbound = process.message()
            process.send(peer())
            val error = process.message()["error"] as JsonObject
            assertEquals(JsonPrimitive("SYSTEM_DENIED"), error["code"])
            assertEquals(JsonPrimitive("Plugin host request failed"), error["message"])
            assertFalse(error.toString().contains("secret-path"))
            process.send(response(requireNotNull(outbound["id"])))
            call.await()
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }
    @Test(timeout = 15_000) fun differentAuthorityCannotReuseResidentEvenWithIdenticalStrings() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        try {
            val first = async { request(transport, context()) }
            process.message().let { process.send(response(requireNotNull(it["id"]))) }
            first.await()
            val error = failure { request(transport, context()) }
            assertEquals("PLUGIN_CONTEXT_MISMATCH", error.code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertFalse(process.isAlive)
        } finally { transport.close() }
    }
    @Test(timeout = 15_000) fun idlePartialCallbackCannotBorrowTheNextInvocation() = runBlocking<Unit> {
        val waitingForNewline = CompletableDeferred<Unit>()
        val partial = peer("split").toString().toByteArray()
        val firstReply = response(JsonPrimitive(1))
        val beforeNewline = firstReply.toString().toByteArray().size + 1 + partial.size
        val process = PluginFakeProcess { input -> object : java.io.FilterInputStream(input) {
            var seen = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (seen == beforeNewline) waitingForNewline.complete(Unit)
                return super.read(b, off, len).also { seen += it }
            }
        } }
        val transport = PluginProcessTransport({ process }, resident = true)
        val called = AtomicInteger()
        try {
            val source = context()
            val initial = async { request(transport, source) }
            assertEquals(firstReply["id"], process.message()["id"])
            process.send(firstReply)
            initial.await()
            process.raw(partial)
            withTimeout(5_000) { waitingForNewline.await() }
            val next = async { request(transport, source) { _, _ -> called.incrementAndGet(); empty } }
            val rpc = process.message()
            process.raw(byteArrayOf(10))
            val denied = process.message()
            assertEquals(JsonPrimitive("split"), denied["id"])
            assertEquals(JsonPrimitive("PLUGIN_CONTEXT_REQUIRED"), (denied["error"] as JsonObject)["code"])
            process.send(response(rpc.getValue("id")))
            assertEquals(JsonPrimitive("done"), next.await())
            assertEquals(0, called.get())
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }

    @Test(timeout = 15_000) fun sameHostAuthorityCanIssueSequentialCallsAndIdleReverseIsDenied() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        val context = context()
        val called = AtomicInteger()
        try {
            val first = async { request(transport, context, host = { _, _ -> called.incrementAndGet(); JsonPrimitive("host") }) }
            process.message().let { process.send(response(requireNotNull(it["id"]))) }
            first.await()
            process.send(peer("idle"))
            val idle = process.message()
            assertEquals(JsonPrimitive("PLUGIN_CONTEXT_REQUIRED"), (idle["error"] as JsonObject)["code"])
            val second = async { request(transport, context.guarded(context.checkCurrent)) }
            process.message().let { process.send(response(requireNotNull(it["id"]))) }
            second.await()
            assertEquals(0, called.get())
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }
    @Test(timeout = 15_000) fun oldHostTaskIsCancelledAndNeverRoutesIntoNewAuthority() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        try {
            val first = async {
                request(transport, host = { _, _ ->
                    entered.complete(Unit)
                    try { CompletableDeferred<Unit>().await(); JsonPrimitive("unreachable") }
                    finally { cancelled.complete(Unit) }
                })
            }
            val outbound = process.message()
            process.send(peer())
            withTimeout(5_000) { entered.await() }
            process.send(response(requireNotNull(outbound["id"])))
            first.await()
            withTimeout(5_000) { cancelled.await() }
            var newHostCalls = 0
            assertEquals("PLUGIN_CONTEXT_MISMATCH", failure { request(transport, context("two"), host = { _, _ -> newHostCalls++; JsonPrimitive("wrong") }) }.code)
            assertEquals(0, newHostCalls)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }
    @Test(timeout = 15_000) fun explicitlyGrantedBackgroundAuthorityCanPublishAfterItsHandlerReturns() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        val context = context().withIdleCallbacks()
        var callbacks = 0
        try {
            val first = async { request(transport, context, host = { method, _ ->
                assertEquals("host.sessionSource.setSessions", method)
                callbacks++
                JsonPrimitive("published")
            }) }
            process.message().let { process.send(response(requireNotNull(it["id"]))) }
            first.await()
            process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "idle-publish"); put("method", "host.sessionSource.setSessions"); put("params", empty) })
            assertEquals(JsonPrimitive("published"), process.message()["result"])
            assertEquals(1, callbacks)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }

    @Test(timeout = 15_000) fun idleBackgroundPublishingNeverGrantsAnArbitraryHostMethod() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        var callbacks = 0
        try {
            val first = async { request(transport, context().withIdleCallbacks(), host = { _, _ -> callbacks++; JsonPrimitive("bad") }) }
            process.message().let { process.send(response(requireNotNull(it["id"]))) }
            first.await()
            process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "idle-command"); put("method", "host.bash"); put("params", empty) })
            assertEquals(JsonPrimitive("PLUGIN_CONTEXT_REQUIRED"), (process.message()["error"] as JsonObject)["code"])
            assertEquals(0, callbacks)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }

    @Test(timeout = 15_000) fun backgroundSourceRevocationPreventsAPreviouslyAllowedLatePublish() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        var callbacks = 0
        try {
            val first = async { request(transport, context { if (!active.get()) throw kotlinx.coroutines.CancellationException("revoked") }.withIdleCallbacks(),
                host = { _, _ -> callbacks++; JsonPrimitive("bad") }) }
            process.message().let { process.send(response(requireNotNull(it["id"]))) }
            first.await(); active.set(false)
            process.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "late-publish"); put("method", "host.sessionSource.setSessions"); put("params", empty) })
            withTimeout(5_000) { transport.awaitClosed() }
            assertEquals(0, callbacks)
            assertFalse(process.isAlive)
        } finally { transport.close() }
    }

    @Test(timeout = 15_000) fun timeoutClosesProcessAndFailsRequest() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        try {
            val call = async { failure { request(transport, timeout = 1_000) } }
            process.message()
            assertEquals("PLUGIN_TIMEOUT", call.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertFalse(process.isAlive)
        } finally { transport.close() }
    }
    @Test(timeout = 15_000) fun callerCancellationClosesStreamsAndPendingInvocation() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        try {
            val call = async { request(transport) }
            process.message()
            call.cancelAndJoin()
            withTimeout(5_000) { transport.awaitClosed() }
            assertFalse(process.isAlive)
            assertTrue(process.outputClosed.get())
            assertTrue(process.errorClosed.get())
        } finally { transport.close() }
    }
    @Test(timeout = 15_000) fun lateStartAfterCloseIsDestroyedBeforeClosedCallbackReleasesSlot() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val process = PluginFakeProcess()
        val callbacks = AtomicInteger()
        val transport = PluginProcessTransport({
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            process
        }, onClosed = { assertFalse(process.isAlive); callbacks.incrementAndGet() })
        try {
            val call = async { runCatching { request(transport) } }
            withTimeout(5_000) { entered.await() }
            transport.close()
            assertTrue(process.isAlive)
            assertEquals(0, callbacks.get())
            release.countDown()
            call.await()
            withTimeout(5_000) { transport.awaitClosed() }
            assertFalse(process.isAlive)
            assertEquals(1, callbacks.get())
        } finally { release.countDown(); transport.close() }
    }
    @Test(timeout = 15_000) fun malformedJsonDuplicateFieldsAndNumericVersionCloseRpc() = runBlocking<Unit> {
        for (line in listOf("not-json\n", "{\"jsonrpc\":\"2.0\",\"id\":1,\"id\":1,\"result\":0}\n",
            "{\"jsonrpc\":2.0,\"id\":1,\"result\":0}\n", "{\"jsonrpc\":\"2.0\",\"method\":\"x\",\"params\":[]}\n")) {
            val process = PluginFakeProcess()
            val transport = PluginProcessTransport({ process })
            try {
                val call = async { failure { request(transport) } }
                process.message()
                process.raw(line.toByteArray())
                assertEquals("PLUGIN_RPC_INVALID", call.await().code)
                withTimeout(5_000) { transport.awaitClosed() }
            } finally { transport.close() }
        }
    }
    @Test(timeout = 15_000) fun duplicateOutstandingReverseIdsCloseWithoutSecondNativeCallback() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val transport = PluginProcessTransport({ process })
        val entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        try {
            val call = async { failure { request(transport, host = { _, _ ->
                calls.incrementAndGet()
                entered.complete(Unit)
                CompletableDeferred<JsonElement>().await()
            }) } }
            process.message()
            process.send(peer("duplicate"))
            withTimeout(5_000) { entered.await() }
            process.send(peer("duplicate"))
            assertEquals("PLUGIN_RPC_INVALID", call.await().code)
            assertEquals(1, calls.get())
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }
    @Test(timeout = 15_000) fun hostRequestBudgetIsBoundedAndReleasedAfterClose() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val budget = PluginRequestBudget(1)
        val transport = PluginProcessTransport({ process }, hostBudget = budget)
        val entered = CompletableDeferred<Unit>()
        try {
            val call = async { failure { request(transport, host = { _, _ -> entered.complete(Unit); CompletableDeferred<JsonElement>().await() }) } }
            process.message()
            process.send(peer("first"))
            withTimeout(5_000) { entered.await() }
            process.send(peer("second"))
            assertEquals("PLUGIN_HOST_BUSY", call.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertTrue(budget.acquire())
            budget.release()
        } finally { transport.close() }
    }
    @Test(timeout = 15_000) fun staleContextAbortsReverseRequestBeforeNativeCallback() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val transport = PluginProcessTransport({ process })
        var calls = 0
        try {
            val call = async { failure { request(transport, context(check = { if (!current.get()) throw PluginProcessException("STALE", "stale") }), host = { _, _ -> calls++; JsonPrimitive("wrong") }) } }
            process.message()
            current.set(false)
            process.send(peer())
            assertEquals("STALE", call.await().code)
            assertEquals(0, calls)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }
    @Test(timeout = 15_000) fun binaryAnnouncementAuthenticatesBeforeTheFirstRequestAndNeverWritesStdio() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        try {
            pipe.announce(process)
            val call = async { request(transport) }
            pipe.authenticate()
            val outbound = pipe.receive()
            assertEquals(BinaryFrameType.REQ, outbound.type)
            assertEquals(JsonPrimitive("tool.invoke"), PluginBinaryCodec.decodeMeta(outbound.meta)["method"])
            pipe.send(BinaryFrameType.RESP, outbound.streamId, buildJsonObject { put("result", "binary") })
            assertEquals(JsonPrimitive("binary"), call.await())
            assertTrue(process.messages.tryReceive().isFailure)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 15_000) fun selectedBinaryDisconnectNeverReplaysANonIdempotentRequestOverStdio() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        try {
            pipe.announce(process)
            val call = async { failure { request(transport) } }
            pipe.authenticate()
            assertEquals(BinaryFrameType.REQ, pipe.receive().type)
            pipe.server.close()
            assertEquals("PLUGIN_EXITED", call.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertTrue(process.messages.tryReceive().isFailure)
            assertFalse(process.isAlive)
        } finally { transport.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun failedAnnouncedAuthenticationCannotSilentlyFallBackToStdio() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        try {
            pipe.announce(process)
            val call = async { failure { request(transport) } }
            pipe.receive()
            pipe.send(BinaryFrameType.PONG, meta = empty)
            assertEquals("PLUGIN_IPC_AUTH_FAILED", call.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertTrue(process.messages.tryReceive().isFailure)
            assertFalse(process.isAlive)
        } finally { transport.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun oldStdioWithoutCapabilityKeepsItsProtocolEvenAfterALateAnnouncement() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        var connections = 0
        val config = PluginIpcConfig("/root/.aicode/plugins/.ipc/fixture/s", "fixture-token", BinaryConnector {
            connections++; error("Late capability must not connect")
        }, announcementTimeoutMs = 20)
        val transport = PluginProcessTransport({ process }, ipcConfig = config)
        val context = context()
        try {
            val first = async { request(transport, context) }
            process.message().let { process.send(response(it.getValue("id"))) }
            first.await()
            process.send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "ipc.ready"); put("params", buildJsonObject { put("socket", config.containerSocketPath) }) })
            val callbacks = AtomicInteger()
            val second = async { request(transport, context, host = { _, _ -> callbacks.incrementAndGet(); JsonPrimitive("stdio host") }) }
            val outbound = process.message()
            process.send(peer("late-stdio-host"))
            assertEquals(JsonPrimitive("stdio host"), process.message()["result"])
            process.send(response(outbound.getValue("id")))
            second.await()
            assertEquals(1, callbacks.get())
            assertEquals(0, connections)
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() } }
    }

    @Test(timeout = 15_000) fun binaryHostCallbacksUseJsonAuthorityAndRejectRawPayloadWithoutCallingHost() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val budget = PluginRequestBudget(2)
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config(), hostBudget = budget)
        val calls = AtomicInteger()
        try {
            pipe.announce(process)
            val call = async { request(transport, host = { method, _ ->
                assertEquals("host.app.info", method); calls.incrementAndGet(); JsonPrimitive("host-json")
            }) }
            pipe.authenticate()
            val outbound = pipe.receive()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, buildJsonObject { put("method", "host.app.info"); put("params", empty) }, byteArrayOf(1))
            val denied = pipe.receive()
            assertEquals(BinaryFrameType.ERR, denied.type)
            assertEquals(JsonPrimitive("BINARY_PAYLOAD_UNSUPPORTED"), PluginBinaryCodec.decodeMeta(denied.meta)["code"])
            assertEquals(0, calls.get())
            pipe.send(BinaryFrameType.REQ, 0x80000002u, buildJsonObject { put("method", "host.app.info"); put("params", empty) })
            assertEquals(JsonPrimitive("host-json"), PluginBinaryCodec.decodeMeta(pipe.receive().meta)["result"])
            pipe.send(BinaryFrameType.RESP, outbound.streamId, buildJsonObject { put("result", "done") })
            call.await()
            assertEquals(1, calls.get())
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
        assertTrue(budget.acquire()); budget.release()
    }

    @Test(timeout = 15_000) fun binaryCallbackStartedInEarlierInvocationNeverUsesALaterInvocation() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val budget = PluginRequestBudget(1)
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config(), hostBudget = budget)
        val sameAuthority = context()
        val calls = AtomicInteger()
        try {
            pipe.announce(process)
            val first = async { request(transport, sameAuthority, host = { _, _ -> calls.incrementAndGet(); JsonPrimitive("old") }) }
            pipe.authenticate()
            val firstRequest = pipe.receive()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, buildJsonObject { put("method", "host.app.info"); put("streamed", true) })
            pipe.send(BinaryFrameType.EVENT, meta = buildJsonObject { put("name", "barrier"); put("payload", "first") })
            pipe.send(BinaryFrameType.RESP, firstRequest.streamId, buildJsonObject { put("result", "first") })
            first.await()
            assertFalse(budget.acquire())
            val second = async { failure { request(transport, sameAuthority, host = { _, _ -> calls.incrementAndGet(); JsonPrimitive("later") }) } }
            pipe.receive()
            pipe.send(BinaryFrameType.STREAM_END, 0x80000001u)
            assertEquals("PLUGIN_CONTEXT_REQUIRED", second.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertEquals(0, calls.get())
            assertTrue(budget.acquire()); budget.release()
        } finally { transport.close(); withTimeout(5_000) { transport.awaitClosed() }; pipe.close() }
    }

    @Test(timeout = 15_000) fun binaryHostCancellationClosesTheTransportAndDoesNotLeakAHostResponse() = runBlocking<Unit> {
        val process = PluginFakeProcess()
        val pipe = PluginBinaryPipe()
        val transport = PluginProcessTransport({ process }, ipcConfig = pipe.config())
        try {
            pipe.announce(process)
            val call = async { failure { request(transport, host = { _, _ -> throw CancellationException("Source changed") }) } }
            pipe.authenticate()
            pipe.receive()
            pipe.send(BinaryFrameType.REQ, 0x80000001u, buildJsonObject { put("method", "host.app.info") })
            assertEquals("PLUGIN_CONTEXT_REQUIRED", call.await().code)
            withTimeout(5_000) { transport.awaitClosed() }
            assertTrue(process.messages.tryReceive().isFailure)
        } finally { transport.close(); pipe.close() }
    }

    @Test(timeout = 15_000) fun localRuntimeUnknownCleanupIsReturnedAndCannotBecomeAClosedSuccessProof() = runBlocking<Unit> {
        val delegate = PluginFakeProcess()
        val process = PluginCleanupProcess(delegate, com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN)
        val cleanup = CompletableDeferred<com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup>()
        val transport = PluginProcessTransport({ process }, onCleanup = { cleanup.complete(it) })
        try {
            val call = async { request(transport) }
            delegate.message().let { delegate.send(response(it.getValue("id"))) }
            call.await()
            transport.close()
            assertEquals(com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN, withTimeout(5_000) { transport.awaitClosed() })
            assertEquals(com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup.UNKNOWN, cleanup.await())
        } finally { transport.close() }
    }

    @Test fun boundedReaderAcceptsSplitUtf8CrLfAndExactLimit() {
        val bytes = "é\r\nnext\n".toByteArray()
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1))
        }
        val reader = PluginBoundedLineReader(input, maxLineBytes = 4)
        assertEquals("é", reader.readLine())
        assertEquals("next", reader.readLine())
        assertNull(reader.readLine())
    }
    @Test fun boundedReaderRejectsMalformedUtf8TruncationZeroProgressAndLimits() {
        fun code(input: InputStream, line: Int = 10, total: Long = 100): String = try {
            PluginBoundedLineReader(input, line, total).readLine(); error("expected failure")
        } catch (error: PluginProcessException) { error.code }
        assertEquals("PLUGIN_RPC_INVALID", code(byteArrayOf(0xc3.toByte(), 0x28, 10).inputStream()))
        assertEquals("PLUGIN_RPC_TRUNCATED", code("partial".byteInputStream()))
        assertEquals("PLUGIN_LINE_LIMIT", code("longer\n".byteInputStream(), line = 5))
        assertEquals("PLUGIN_OUTPUT_LIMIT", code("okay\n".byteInputStream(), total = 4))
        assertEquals("PLUGIN_STREAM_STALLED", code(object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }))
    }
    @Test fun boundedReaderChecksSourceAroundEveryActualChunkRead() {
        var checks = 0
        val reader = PluginBoundedLineReader("one\ntwo\n".byteInputStream(), checkCurrent = { checks++ })
        assertEquals("one", reader.readLine())
        assertEquals(2, checks)
        assertEquals("two", reader.readLine())
        assertEquals(2, checks)
        assertNull(reader.readLine())
        assertEquals(4, checks)
    }
}
