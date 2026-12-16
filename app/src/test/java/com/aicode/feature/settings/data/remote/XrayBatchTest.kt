package com.aicode.feature.settings.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.feature.settings.domain.model.XrayNode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayBatchTest {
    private fun node(n: Int) = XrayNode.parse("trojan://fixture@node$n.example.test:443#Node$n")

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
        core.pingGroups(List(64, ::node)) { index, delays ->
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
            original.pingGroups(listOf(node(1))) { _, _ -> throw AssertionError("Late result") }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            first.cancel()
            val replacement = XrayCore { throw AssertionError("Second invocation") }
            val queued = launch(start = CoroutineStart.UNDISPATCHED) {
                replacement.pingGroups(listOf(node(2))) { _, _ -> throw AssertionError("Cancelled probe") }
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
            core.pingGroups(List(6, ::node)) { _, _ -> delivered = true }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, calls)
        assertFalse(delivered)
    }
}
