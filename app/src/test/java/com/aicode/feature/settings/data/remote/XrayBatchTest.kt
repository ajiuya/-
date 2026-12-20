package com.aicode.feature.settings.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.domain.model.XrayNode
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayBatchTest {
    private fun node(n: Int) = XrayNode.parse("trojan://fixture@node$n.example.test:443#Node$n")

    private class ProbeCore {
        var running = false
        var stopped = 0
        var rejectStop = false
        var rejectStart = false
        val configs = mutableListOf<JsonObject>()
        val core = XrayCore { request ->
            val message = Json.parseToJsonElement(request).jsonObject
            when (message.getValue("method").jsonPrimitive.content) {
                "runXray" -> {
                    assertFalse(running)
                    val config = message.getValue("payload").jsonObject.getValue("xrayJson").jsonPrimitive.content
                    configs += Json.parseToJsonElement(config).jsonObject
                    check(!rejectStart)
                    running = true
                }
                "getXrayState" -> Unit
                "stopXray" -> {
                    stopped++
                    if (!rejectStop) running = false
                }
                else -> throw AssertionError("Unexpected native probe")
            }
            """{"success":true,"data":{"running":$running}}"""
        }
    }

    @Test(timeout = 15000)
    fun manualBatchesBindEachAuthenticatedListenerToItsOwnOutboundAndPreserveOrder() = runBlocking {
        val vmess = """{"add":"[2001:db8::8]","port":80,"id":"12345678-1234-4abc-8def-0123456789ab","net":"tcp","type":"http","host":"edge.example.test","path":"/"}"""
        val nodes = listOf(XrayNode.parse("vmess://" + Base64.getEncoder().encodeToString(vmess.toByteArray()))) + List(63, ::node)
        val fixture = ProbeCore()
        val results = mutableListOf<Int>()
        val barrier = CountDownLatch(8)
        fixture.core.pingGroups(nodes, XrayProbe.LATENCY, probe = { proxy ->
            val settings = fixture.configs.last()
            val inbounds = settings.getValue("inbounds").jsonArray.map { it.jsonObject }
            val index = inbounds.indexOfFirst { it.getValue("port").jsonPrimitive.int == proxy.socksPort }
            val inbound = inbounds[index]
            assertEquals(LoopbackProxy.HOST, inbound.getValue("listen").jsonPrimitive.content)
            assertEquals("socks", inbound.getValue("protocol").jsonPrimitive.content)
            val socks = inbound.getValue("settings").jsonObject
            assertEquals("password", socks.getValue("auth").jsonPrimitive.content)
            assertFalse(socks.getValue("udp").jsonPrimitive.boolean)
            val account = socks.getValue("accounts").jsonArray.single().jsonObject
            assertTrue(proxy.password == account.getValue("pass").jsonPrimitive.content)
            assertEquals(proxy.username, account.getValue("user").jsonPrimitive.content)
            val rules = settings.getValue("routing").jsonObject.getValue("rules").jsonArray
            val rule = rules.single { it.jsonObject.getValue("inboundTag").jsonArray.single() == inbound["tag"] }.jsonObject
            val outputs = settings.getValue("outbounds").jsonArray
            assertEquals("blackhole", outputs.first().jsonObject.getValue("protocol").jsonPrimitive.content)
            val outbound = outputs.single { it.jsonObject["tag"] == rule["outboundTag"] }.jsonObject
            val position = results.size + index
            assertEquals(nodes[position].outbound(), JsonObject(outbound - "tag"))
            barrier.countDown()
            assertTrue(barrier.await(5, TimeUnit.SECONDS))
            when (position) {
                1 -> throw SocketTimeoutException()
                2 -> throw ProtocolException()
                3 -> throw IOException()
                else -> position.toLong()
            }
        }) { index, group ->
            assertFalse(fixture.running)
            assertEquals(index + 1, fixture.stopped)
            results += group.toList()
        }
        assertEquals(List(8) { 8 }, fixture.configs.map { it.getValue("inbounds").jsonArray.size })
        assertEquals(listOf(0, XrayCore.TIMED_OUT, XrayCore.BAD_RESPONSE, XrayCore.FAILED) + (4..63), results)
    }

    @Test(timeout = 10000)
    fun fastResultsArriveBeforeTheSlowNodeAndOnlyCommitAfterShutdown() = runBlocking {
        val fixture = ProbeCore()
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val quick = CountDownLatch(4)
        val started = AtomicInteger()
        val positions = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        val final = mutableListOf<Int>()
        val job = launch(Dispatchers.IO) {
            fixture.core.pingGroups(List(5, ::node), XrayProbe.LATENCY, probe = {
                if (started.incrementAndGet() == 1) {
                    waiting.complete(Unit)
                    release.await()
                    900L
                } else 35L
            }, onProgress = { position, result ->
                assertTrue(fixture.running)
                check(positions.put(position, result) == null)
                if (result == 35) quick.countDown()
            }) { _, group ->
                assertFalse(fixture.running)
                final += group.toList()
            }
        }
        waiting.await()
        try {
            assertTrue(quick.await(4, TimeUnit.SECONDS))
            assertEquals(4, positions.size)
            assertTrue(final.isEmpty())
        } finally {
            release.complete(Unit)
            job.join()
        }
        assertEquals(5, final.size)
        assertEquals(final, (0..4).map { positions[it] })
        assertEquals(1, fixture.stopped)
    }

    @Test
    fun coreStartFailureIsNotAttributedToRemoteConnections() = runBlocking {
        val fixture = ProbeCore().apply { rejectStart = true }
        val results = mutableListOf<Int>()
        fixture.core.pingGroups(List(9, ::node), XrayProbe.LATENCY, probe = { 85L }) { index, group ->
            assertFalse(fixture.running)
            if (index == 0) fixture.rejectStart = false
            results += group.toList()
        }
        assertEquals(List(8) { XrayCore.START_FAILED } + 85, results)
        assertEquals(2, fixture.stopped)
    }

    @Test
    fun transientManualFailuresCanRetryOnceButNeverExtendTheDeadline() = runTest {
        val proxy = LoopbackProxy.allocateProbes(1).single()
        for (failure in listOf(EOFException(), ConnectException(), SocketException("Connection reset"),
            SocketException("SOCKS: Connection refused"))) {
            val timeouts = mutableListOf<Long>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val latency = probeManualLatency(proxy, deadline, 1) { current, timeout, target ->
                assertTrue(proxy === current)
                assertEquals(XrayProbe.LATENCY, target)
                timeouts += timeout
                if (timeouts.size == 1) throw failure
                37L
            }
            assertEquals(37L, latency)
            assertEquals(2, timeouts.size)
            assertTrue(timeouts.first() in 1L..5000L && timeouts.last() in 1L..timeouts.first())
        }
        for (failure in listOf(SocketTimeoutException(), ProtocolException(), SocketException("SOCKS authentication failed"),
            SSLHandshakeException("connection reset"), IOException("unclassified"), EOFException())) {
            var attempts = 0
            val result = runCatching {
                probeManualLatency(proxy, System.nanoTime() + TimeUnit.SECONDS.toNanos(5), 1) { _, _, _ ->
                    attempts++
                    throw failure
                }
            }
            assertTrue(result.exceptionOrNull() === failure)
            assertEquals(if (failure is EOFException) 2 else 1, attempts)
        }
        var attempts = 0
        val result = runCatching {
            probeManualLatency(proxy, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100), 1) { _, _, _ ->
                attempts++
                throw EOFException()
            }
        }
        assertTrue(result.exceptionOrNull() is EOFException)
        assertEquals(1, attempts)
    }

    @Test(timeout = 10000)
    fun cancellingManualMeasurementsStopsTheTemporaryCoreWithoutDelivering() = runBlocking {
        val fixture = ProbeCore()
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            fixture.core.pingGroups(List(9, ::node), XrayProbe.LATENCY, probe = {
                entered.complete(Unit)
                awaitCancellation()
            }) { _, _ -> throw AssertionError("Late result") }
        }
        entered.await()
        job.cancelAndJoin()
        assertEquals(1, fixture.configs.size)
        assertEquals(1, fixture.stopped)
        assertFalse(fixture.running)
    }

    @Test
    fun unconfirmedStopBlocksFurtherBatchesAndDelivery() {
        val fixture = ProbeCore().apply { rejectStop = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                fixture.core.pingGroups(List(9, ::node), XrayProbe.LATENCY, probe = { 7L }) { _, _ ->
                    throw AssertionError("Cleanup not confirmed")
                }
            }
        }
        assertEquals(1, fixture.configs.size)
        assertEquals(1, fixture.stopped)
        val replacement = ProbeCore()
        try {
            for (target in XrayProbe.entries) {
                assertThrows(IllegalStateException::class.java) {
                    runBlocking {
                        replacement.core.pingGroups(listOf(node(1)), target, probe = { 11L }) { _, _ ->
                            throw AssertionError("Previous core is still running")
                        }
                    }
                }
            }
            assertTrue(replacement.configs.isEmpty())
            assertTrue(fixture.running)
        } finally {
            fixture.rejectStop = false
            runBlocking {
                replacement.core.pingGroups(listOf(node(1)), XrayProbe.LATENCY, probe = { 11L }) { _, delays ->
                    assertArrayEquals(intArrayOf(11), delays)
                }
            }
        }
        assertFalse(fixture.running)
        assertEquals(1, replacement.configs.size)
    }

    @Test
    fun requestsOnlyStoredOutboundsAndKeepsZeroTimeoutAndFailureDistinct() {
        val nodes = List(5, ::node)
        val core = XrayCore { request ->
            val message = Json.parseToJsonElement(request).jsonObject
            assertEquals("pingBatch", message.getValue("method").jsonPrimitive.content)
            assertEquals(3, message.getValue("apiVersion").jsonPrimitive.int)
            val payload = message.getValue("payload").jsonObject
            assertEquals(setOf("url", "timeout", "configs"), payload.keys)
            assertEquals(AppProxy.PROBE_URL, payload.getValue("url").jsonPrimitive.content)
            assertEquals(5, payload.getValue("timeout").jsonPrimitive.int)
            val outbounds = payload.getValue("configs").jsonArray.map { entry ->
                val config = Json.parseToJsonElement(entry.jsonObject.getValue("xrayJson").jsonPrimitive.content).jsonObject
                assertEquals(setOf("outbounds"), config.keys)
                config.getValue("outbounds").jsonArray.single().jsonObject
            }
            assertEquals(nodes.map { it.outbound() }, outbounds)
            """{"success":true,"data":{"results":[
               {"success":true,"delay":0},{"success":true,"delay":186},
               {"success":false,"delay":11000,"error":"deadline"},
               {"success":false,"delay":10000,"error":"private diagnostic"},
               {"success":false,"delay":33}]}}"""
        }
        assertArrayEquals(intArrayOf(0, 186, XrayCore.TIMED_OUT, XrayCore.FAILED, XrayCore.FAILED), core.pingBatch(nodes))
    }

    @Test
    fun groupsAll64NodesAndIsolatesMalformedOrRejectedGroups() = runTest {
        val sizes = mutableListOf<Int>()
        val core = XrayCore { request ->
            val payload = Json.parseToJsonElement(request).jsonObject.getValue("payload").jsonObject
            val count = payload.getValue("configs").jsonArray.size
            sizes += count
            when (sizes.size) {
                1 -> """{"success":false,"error":"internal fixture"}"""
                2 -> """{"success":true,"data":{"results":[{"success":true,"delay":99}]}}"""
                else -> {
                    val results = List(count) { """{"success":true,"delay":${sizes.size}}""" }
                    """{"success":true,"data":{"results":$results}}"""
                }
            }
        }
        val output = mutableListOf<Int>()
        core.pingGroups(List(64, ::node), XrayProbe.ROUTE) { index, delays ->
            assertEquals(sizes.lastIndex, index)
            output += delays.toList()
        }
        assertEquals(List(12) { 5 } + 4, sizes)
        assertEquals(List(10) { XrayCore.FAILED } + List(54) { 3 + it / 5 }, output)
    }

    @Test
    fun cancelledRebindDoesNotQueueAnotherCallBehindUninterruptibleNativeWork() = runBlocking {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val original = XrayCore {
            entered.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            """{"success":false}"""
        }
        val first = launch(Dispatchers.IO) {
            original.pingGroups(listOf(node(1)), XrayProbe.ROUTE) { _, _ -> throw AssertionError("Late result") }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            first.cancel()
            val replacement = XrayCore { throw AssertionError("Second invocation") }
            val queued = launch(start = CoroutineStart.UNDISPATCHED) {
                replacement.pingGroups(listOf(node(2)), XrayProbe.LATENCY) { _, _ -> throw AssertionError("Cancelled probe") }
            }
            queued.cancelAndJoin()
            assertTrue(queued.isCancelled)
        } finally {
            finish.countDown()
            first.join()
        }
    }

    @Test
    fun cancellationInsideNativeCallSuppressesResultsAndFurtherGroups() = runTest {
        var calls = 0
        var delivered = false
        val job = launch {
            val core = XrayCore {
                calls++
                cancel()
                """{"success":false}"""
            }
            core.pingGroups(List(6, ::node), XrayProbe.ROUTE) { _, _ -> delivered = true }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, calls)
        assertFalse(delivered)
    }
}
