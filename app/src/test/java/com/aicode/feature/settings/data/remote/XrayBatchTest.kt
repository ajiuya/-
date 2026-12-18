package com.aicode.feature.settings.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.domain.model.XrayNode
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        val configs = mutableListOf<JsonObject>()
        val core = XrayCore { request ->
            val message = Json.parseToJsonElement(request).jsonObject
            when (message.getValue("method").jsonPrimitive.content) {
                "runXray" -> {
                    assertFalse(running)
                    val config = message.getValue("payload").jsonObject.getValue("xrayJson").jsonPrimitive.content
                    configs += Json.parseToJsonElement(config).jsonObject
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
        val barrier = CountDownLatch(5)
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
        assertEquals(List(12) { 5 } + 4, fixture.configs.map { it.getValue("inbounds").jsonArray.size })
        assertEquals(listOf(0, XrayCore.TIMED_OUT, XrayCore.BAD_RESPONSE, XrayCore.FAILED) + (4..63), results)
    }

    @Test(timeout = 10000)
    fun cancellingManualMeasurementsStopsTheTemporaryCoreWithoutDelivering() = runBlocking {
        val fixture = ProbeCore()
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            fixture.core.pingGroups(List(6, ::node), XrayProbe.LATENCY, probe = {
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
                fixture.core.pingGroups(List(6, ::node), XrayProbe.LATENCY, probe = { 7L }) { _, _ ->
                    throw AssertionError("Cleanup not confirmed")
                }
            }
        }
        assertEquals(1, fixture.configs.size)
        assertEquals(1, fixture.stopped)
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
