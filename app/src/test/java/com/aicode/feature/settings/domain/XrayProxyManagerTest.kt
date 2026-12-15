package com.aicode.feature.settings.domain

import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.repository.XrayNodeStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.BindException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class XrayProxyManagerTest {
    @get:Rule val temp = TemporaryFolder()

    private val id = UUID(0L, 1L).toString()
    private val key = "A".repeat(43)
    private val link = "vless://$id@node.example.test:443?security=reality&flow=xtls-rprx-vision&pbk=$key"
    private val detail = "fixture-internal-diagnostic"
    private val nativeError = """{"success":false,"error":"$detail"}"""
    private val file get() = File(temp.root, "node.enc")
    private var rejectWrite = false
    private val store by lazy {
        XrayNodeStore(file, encrypt = {
            if (rejectWrite) throw IOException(detail)
            it.reversedArray()
        }, decrypt = { it.reversedArray() })
    }

    private val proxy = mockk<LoopbackProxy> {
        every { httpPort } returns 18080
        every { socksPort } returns 11080
        every { username } returns "fixture"
        every { password } returns "fixture-local-only"
        coEvery { awaitReady(any()) } returns Unit
    }
    private val saved = XrayState(name = "Alpha", saved = true)
    private val active = saved.copy(running = true, httpPort = proxy.httpPort, socksPort = proxy.socksPort)
    private val events = mutableListOf<String>()
    private val startCalls = listOf("runXray", "getXrayState")
    private val stopCalls = listOf("stopXray", "getXrayState")
    private var running = false
    private var reply: (String) -> String? = { null }
    private var probe: suspend () -> Long = { 27L }

    @Before
    fun stubPorts() {
        mockkObject(LoopbackProxy.Companion)
        every { LoopbackProxy.allocate() } returns proxy
    }

    @After
    fun restorePorts() {
        unmockkObject(LoopbackProxy.Companion)
    }

    private fun invokeCore(request: String): String {
        val method = Json.parseToJsonElement(request).jsonObject.getValue("method").jsonPrimitive.content
        events += method
        reply(method)?.let { return it }
        when (method) {
            "runXray" -> running = true
            "stopXray" -> running = false
            "getXrayState" -> Unit
            else -> throw AssertionError("Unexpected core method")
        }
        return """{"success":true,"data":{"running":$running}}"""
    }

    private fun TestScope.manager(seed: Boolean = true, onPublish: (LoopbackProxy?) -> Unit = {}): XrayProxyManager {
        if (seed) store.save("$link#Alpha")
        return XrayProxyManager(
            store = store,
            core = XrayCore(::invokeCore),
            scope = this,
            publish = {
                assertTrue(it == null || it === proxy)
                events += if (it == null) "release" else "publish"
                onPublish(it)
            },
            measure = { route, _ ->
                assertTrue(route === proxy)
                events += "measure"
                probe()
            }
        ).also { testScheduler.runCurrent() }
    }

    private fun TestScope.assertSettled(manager: XrayProxyManager, expected: XrayState) {
        testScheduler.runCurrent()
        val actual = manager.state.value
        val text = actual.toString()
        assertFalse(listOf("vless://", id, key, proxy.password, detail).any { it in text })
        assertEquals(expected, actual)
    }

    @Test
    fun emptyStoreIgnoresStartAndProbe() = runTest {
        val manager = manager(seed = false)
        assertSettled(manager, XrayState())
        manager.start()
        assertSettled(manager, XrayState())
        manager.testLatency()
        assertSettled(manager, XrayState())
        assertTrue(events.isEmpty())
        assertFalse(store.exists())
    }

    @Test
    fun damagedRecordRemainsDeletable() = runTest {
        file.writeBytes(byteArrayOf(-1))
        val manager = manager(seed = false)
        val damaged = XrayState(saved = true, error = XrayError.STORAGE)
        assertSettled(manager, damaged)
        manager.start()
        assertSettled(manager, damaged)
        assertTrue(events.isEmpty())
        manager.delete()
        assertSettled(manager, XrayState())
        assertFalse(store.exists())
    }

    @Test
    fun invalidAndUnsupportedLinksAreNotSaved() = runTest {
        val manager = manager(seed = false)
        manager.save("$link#%")
        assertSettled(manager, XrayState(error = XrayError.INVALID_LINK))
        manager.save("$link&type=ws")
        assertSettled(manager, XrayState(error = XrayError.UNSUPPORTED))
        assertFalse(store.exists())
    }

    @Test
    fun failedReplacementPreservesRecordAcrossRestart() = runTest {
        val first = manager(seed = false)
        first.save("$link#Alpha")
        assertSettled(first, saved)
        val before = file.readBytes()
        rejectWrite = true
        first.save("$link#Beta")
        assertSettled(first, saved.copy(error = XrayError.STORAGE))
        assertTrue(before.contentEquals(file.readBytes()))

        val restored = manager(seed = false)
        assertSettled(restored, saved)
        restored.delete()
        assertSettled(restored, XrayState())
        assertFalse(store.exists())
    }

    @Test
    fun replacesLegacyVlessWithVmessThenTrojanAndUsesStoredProtocolForProbesAndStart() = runTest {
        val original = manager()
        assertSettled(original, saved)
        val vmessJson = """{"v":"2","ps":"Beta","add":"vm.example.test","port":"8080","id":"$id","aid":"0","net":"ws","path":"/demo","host":"ws.example.test","scy":"auto","tls":""}"""
        val vmess = "vmess://" + Base64.getEncoder().encodeToString(vmessJson.encodeToByteArray())
        val trojan = "trojan://fixture-only@edge.example.test:443?type=tcp&security=tls&headerType=&sni=service.example.test#Gamma"
        for ((raw, label) in listOf(vmess to "Beta", trojan to "Gamma")) {
            val expected = XrayState(name = label, saved = true)
            original.save(raw)
            assertSettled(original, expected)
            val restored = manager(seed = false)
            assertSettled(restored, expected)
            assertEquals(raw.substringBefore(':'), store.read().outbound().getValue("protocol").jsonPrimitive.content)
            restored.testLatency()
            assertSettled(restored, expected.copy(latencyMs = 27L))
            restored.start()
            assertSettled(restored, active.copy(name = label))
            restored.stop()
            assertSettled(restored, expected)
            restored.save("vmess://%")
            assertSettled(restored, expected.copy(error = XrayError.INVALID_LINK))
            assertEquals(label, store.read().displayName)
        }
    }

    @Test
    fun confirmedStartPublishesAndLocksEditsUntilStop() = runTest {
        val manager = manager()
        manager.start()
        assertSettled(manager, active)
        assertEquals(startCalls + "publish", events)
        manager.save("$link#Beta")
        assertSettled(manager, active)
        manager.delete()
        assertSettled(manager, active)
        assertTrue(store.read().displayName == saved.name)
        manager.stop()
        assertSettled(manager, saved)
        assertEquals(startCalls + "publish" + "release" + stopCalls, events)
    }

    @Test
    fun portFailureNeverRunsOrPublishes() = runTest {
        every { LoopbackProxy.allocate() } throws BindException(detail)
        val manager = manager()
        manager.start()
        assertSettled(manager, saved.copy(error = XrayError.START))
        assertEquals(stopCalls, events)
    }

    @Test
    fun missingOrUnconfirmedCoreNeverPublishes() = runTest {
        val manager = manager()
        reply = { throw UnsatisfiedLinkError(detail) }
        manager.start()
        assertSettled(manager, saved.copy(error = XrayError.CORE))
        assertEquals(listOf("runXray"), events)

        events.clear()
        reply = { if (it == "getXrayState") """{"success":true,"data":{"running":false}}""" else null }
        manager.start()
        assertSettled(manager, saved.copy(error = XrayError.START))
        assertEquals(startCalls + stopCalls, events)
    }

    @Test
    fun rejectedRunStopsWithoutPublishing() = runTest {
        val manager = manager()
        reply = { if (it == "runXray") nativeError else null }
        manager.start()
        assertSettled(manager, saved.copy(error = XrayError.START))
        assertEquals(listOf("runXray") + stopCalls, events)
    }

    @Test
    fun failedPublicationReleasesRouteAndStopsCore() = runTest {
        val manager = manager { if (it != null) throw IOException(detail) }
        manager.start()
        assertSettled(manager, saved.copy(error = XrayError.START))
        assertEquals(startCalls + "publish" + "release" + stopCalls, events)
    }

    @Test
    fun stopFailureClearsRouteAndHidesNativeDetails() = runTest {
        val manager = manager()
        manager.start()
        assertSettled(manager, active)
        reply = { nativeError }
        manager.stop()
        assertSettled(manager, saved.copy(error = XrayError.STOP))
        assertEquals(startCalls + "publish" + "release" + "stopXray", events)
    }

    @Test
    fun temporaryProbeDropsOverlappingActionsWithoutPublishing() = runTest {
        val manager = manager()
        manager.testLatency()
        manager.testLatency()
        manager.start()
        manager.delete()
        assertEquals(saved.copy(busy = true, testing = true), manager.state.value)
        assertSettled(manager, saved.copy(latencyMs = 27L))
        assertEquals(startCalls + "measure" + stopCalls, events)
        assertTrue(store.exists())
    }

    @Test
    fun localPortTimeoutDoesNotPublishOrMeasure() = runTest {
        val manager = manager()
        coEvery { proxy.awaitReady(any()) } throws SocketTimeoutException(detail)
        manager.start()
        assertSettled(manager, saved.copy(error = XrayError.LISTENER))
        assertEquals(startCalls + stopCalls, events)
        events.clear()
        manager.testLatency()
        assertSettled(manager, saved.copy(error = XrayError.LISTENER))
        assertEquals(startCalls + stopCalls, events)
    }

    @Test
    fun transientColdConnectionFailureCanRecoverWithinOneProbe() = runTest {
        val manager = manager()
        var attempts = 0
        probe = {
            if (++attempts == 1) throw ConnectException(detail)
            31L
        }
        manager.testLatency()
        testScheduler.advanceUntilIdle()
        assertSettled(manager, saved.copy(latencyMs = 31))
        assertEquals(startCalls + listOf("measure", "measure") + stopCalls, events)
    }

    @Test
    fun socksConnectionRefusalCanRecoverButAuthenticationFailureIsFinal() = runTest {
        val manager = manager()
        var attempts = 0
        probe = {
            if (++attempts == 1) throw SocketException("SOCKS: Connection refused")
            19L
        }
        manager.testLatency()
        testScheduler.advanceUntilIdle()
        assertSettled(manager, saved.copy(latencyMs = 19))
        assertEquals(2, attempts)
        events.clear()
        probe = { throw SocketException("SOCKS authentication failed") }
        manager.testLatency()
        testScheduler.advanceUntilIdle()
        assertSettled(manager, saved.copy(error = XrayError.PROBE))
        assertEquals(startCalls + "measure" + stopCalls, events)
    }

    @Test
    fun persistentEarlyEofHasABoundedRetryAndClosesOnlyOnce() = runTest {
        val manager = manager()
        probe = { throw java.io.EOFException(detail) }
        manager.testLatency()
        testScheduler.advanceUntilIdle()
        assertSettled(manager, saved.copy(error = XrayError.PROBE))
        assertEquals(startCalls + List(3) { "measure" } + stopCalls, events)
    }

    @Test
    fun certificateAndHttpFailuresAreNotRetried() = runTest {
        val manager = manager()
        for ((failure, error) in listOf(
            SSLHandshakeException(detail).apply { initCause(java.security.cert.CertificateException()) } to XrayError.TLS,
            SSLPeerUnverifiedException(detail) to XrayError.TLS,
            java.net.ProtocolException(detail) to XrayError.RESPONSE
        )) {
            events.clear()
            probe = { throw failure }
            manager.testLatency()
            testScheduler.advanceUntilIdle()
            assertSettled(manager, saved.copy(error = error))
            assertEquals(startCalls + "measure" + stopCalls, events)
        }
    }

    @Test
    fun cancellationBeforeDispatchReleasesTheLockAndBusyState() = runTest {
        val manager = manager()
        manager.testLatency()
        coroutineContext[Job]!!.children.single().cancel()
        assertSettled(manager, saved)
        assertTrue(events.isEmpty())
        manager.testLatency()
        assertSettled(manager, saved.copy(latencyMs = 27L))
    }

    @Test
    fun cancellationDuringMeasurementClosesTheTemporaryCoreOnlyOnce() = runTest {
        val manager = manager()
        probe = { awaitCancellation() }
        manager.testLatency()
        testScheduler.runCurrent()
        coroutineContext[Job]!!.children.single().cancel()
        assertSettled(manager, saved)
        assertEquals(startCalls + "measure" + stopCalls, events)
    }

    @Test
    fun runningProbeReusesCoreEvenOnFailure() = runTest {
        val manager = manager()
        manager.start()
        assertSettled(manager, active)
        events.clear()
        manager.testLatency()
        assertSettled(manager, active.copy(latencyMs = 27L))
        probe = { throw IOException(detail) }
        manager.testLatency()
        assertSettled(manager, active.copy(error = XrayError.PROBE))
        assertEquals(listOf("measure", "measure"), events)
        manager.stop()
        assertSettled(manager, saved)
    }

    @Test
    fun probeTimeoutAndErrorBothCloseTemporaryCore() = runTest {
        val manager = manager()
        for ((failure, error) in listOf(
            InterruptedIOException(detail) to XrayError.TIMEOUT,
            IOException(detail) to XrayError.PROBE
        )) {
            events.clear()
            probe = { throw failure }
            manager.testLatency()
            assertSettled(manager, saved.copy(error = error))
            assertEquals(startCalls + "measure" + stopCalls, events)
        }
    }
}
