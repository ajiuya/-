package com.aicode.feature.settings.domain

import androidx.lifecycle.ViewModelStore
import com.aicode.core.net.LoopbackProxy
import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.repository.ProxyConfig
import com.aicode.feature.settings.data.repository.ProxySettingsRepository
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.presentation.XrayViewModel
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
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
    private val legacyId = UUID(0, 0).toString()
    private val saved = XrayState(nodes = listOf(XrayNodeOption(legacyId, "Alpha")), selectedId = legacyId)
    private val active = saved.copy(running = true, httpPort = proxy.httpPort, socksPort = proxy.socksPort)
    private val events = mutableListOf<String>()
    private val startedAddresses = mutableListOf<String>()
    private val betaLink = link.replace("node.example.test", "beta.example.test") + "#Beta"
    private val startCalls = listOf("runXray", "getXrayState")
    private val stopCalls = listOf("stopXray", "getXrayState")
    private var running = false
    private var reply: (String) -> String? = { null }
    private var probe: suspend () -> Long = { 27L }
    private var batch: (List<String>) -> Flow<IntArray> = { throw AssertionError("Unexpected batch probe") }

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
        val call = Json.parseToJsonElement(request).jsonObject
        val method = call.getValue("method").jsonPrimitive.content
        if (method == "runXray") {
            val config = call.getValue("payload").jsonObject.getValue("xrayJson").jsonPrimitive.content
            val outbound = Json.parseToJsonElement(config).jsonObject.getValue("outbounds").jsonArray.single()
            startedAddresses += outbound.jsonObject.getValue("settings").jsonObject.getValue("address").jsonPrimitive.content
        }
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
        if (seed) file.writeBytes("$link#Alpha".encodeToByteArray().reversedArray())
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
            },
            measureAll = { ids -> batch(ids) }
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
        manager.testAll()
        assertSettled(manager, XrayState())
        assertTrue(events.isEmpty())
        assertFalse(store.exists())
    }

    @Test
    fun damagedRecordRemainsDeletable() = runTest {
        file.writeBytes(byteArrayOf(-1))
        val manager = manager(seed = false)
        val damaged = XrayState(unreadable = true, error = XrayError.STORAGE)
        assertSettled(manager, damaged)
        manager.start()
        assertSettled(manager, damaged)
        manager.testAll()
        assertSettled(manager, damaged)
        assertTrue(events.isEmpty())
        manager.delete(null)
        assertSettled(manager, XrayState())
        assertFalse(store.exists())
    }

    @Test
    fun invalidAndUnsupportedLinksAreNotSaved() = runTest {
        val manager = manager(seed = false)
        manager.add("$link#%")
        assertSettled(manager, XrayState(error = XrayError.INVALID_LINK, errorLine = 1))
        manager.add("$link&type=ws")
        assertSettled(manager, XrayState(error = XrayError.UNSUPPORTED, errorLine = 1))
        assertFalse(store.exists())
    }

    @Test
    fun failedReplacementPreservesRecordAcrossRestart() = runTest {
        val first = manager(seed = false)
        first.add("$link#Alpha")
        testScheduler.runCurrent()
        val selectedId = requireNotNull(first.state.value.selectedId)
        val stored = XrayState(nodes = listOf(XrayNodeOption(selectedId, "Alpha")), selectedId = selectedId)
        assertSettled(first, stored.copy(imported = 1))
        val before = file.readBytes()
        rejectWrite = true
        first.replace(selectedId, "$link#Beta")
        assertSettled(first, stored.copy(error = XrayError.STORAGE))
        assertTrue(before.contentEquals(file.readBytes()))

        val restored = manager(seed = false)
        assertSettled(restored, stored)
        restored.delete(selectedId)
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
            val expected = saved.copy(nodes = listOf(XrayNodeOption(legacyId, label)))
            original.replace(legacyId, raw)
            assertSettled(original, expected)
            val restored = manager(seed = false)
            assertSettled(restored, expected)
            assertEquals(raw.substringBefore(':'), store.read().selected.parsed.outbound().getValue("protocol").jsonPrimitive.content)
            restored.testLatency()
            assertSettled(restored, expected.copy(latencyMs = 27L))
            restored.start()
            assertSettled(restored, active.copy(nodes = expected.nodes))
            restored.stop()
            assertSettled(restored, expected)
            restored.replace(legacyId, "vmess://%")
            assertSettled(restored, expected.copy(error = XrayError.INVALID_LINK))
            assertEquals(label, store.read().selected.parsed.displayName)
        }
    }

    @Test
    fun confirmedStartPublishesAndLocksEditsUntilStop() = runTest {
        val manager = manager()
        manager.start()
        assertSettled(manager, active)
        assertEquals(startCalls + "publish", events)
        manager.replace(legacyId, "$link#Beta")
        assertSettled(manager, active)
        manager.delete(legacyId)
        assertSettled(manager, active)
        assertTrue(store.read().selected.parsed.displayName == saved.name)
        manager.stop()
        assertSettled(manager, saved)
        assertEquals(startCalls + "publish" + "release" + stopCalls, events)
    }

    private fun TestScope.runningPair(onPublish: (LoopbackProxy?) -> Unit = {}): XrayProxyManager {
        val manager = manager(onPublish = onPublish)
        manager.start()
        assertSettled(manager, active)
        manager.add(betaLink)
        testScheduler.runCurrent()
        val beta = manager.state.value.nodes.last()
        assertEquals("Beta", beta.name)
        assertSettled(manager, active.copy(nodes = saved.nodes + beta, imported = 1))
        assertEquals(startCalls + "publish", events)
        events.clear()
        return manager
    }

    @Test
    fun chatAndSettingsFollowOneManagerAndOnlyValidEnabledManualConfiguration() = runTest {
        val shared = manager()
        val manual = MutableStateFlow(ProxyConfig(enabled = true, host = "proxy.example.test"))
        val repository = mockk<ProxySettingsRepository> { every { config } returns manual }
        val screens = ViewModelStore()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val settings = XrayViewModel(shared, repository).also { screens.put("settings", it) }
            val chat = XrayViewModel(shared, repository).also { screens.put("chat", it) }
            assertFalse(chat.manualActive.value)
            manual.value = manual.value.copy(port = 8080, enabled = false)
            settings.add(betaLink)
            testScheduler.runCurrent()
            assertFalse(chat.manualActive.value)
            val betaId = chat.state.value.nodes.last().id
            chat.select(betaId)
            testScheduler.runCurrent()
            assertEquals("Beta", settings.state.value.name)
            assertFalse(settings.state.value.running)
            assertTrue(events.isEmpty())
            manual.value = manual.value.copy(enabled = true)
            settings.start()
            testScheduler.runCurrent()
            assertTrue(chat.manualActive.value)
            assertTrue(chat.state.value.running)
            assertEquals("Beta", chat.state.value.name)
            chat.select(legacyId)
            testScheduler.runCurrent()
            assertTrue(settings.state.value.running)
            assertEquals("Alpha", settings.state.value.name)
            chat.stop()
            testScheduler.runCurrent()
            assertFalse(settings.state.value.running)
            assertTrue(settings.manualActive.value)
        } finally {
            screens.clear()
            testScheduler.runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun switchWaitsForListenersBeforePublishingAndRejectsOverlappingOperations() = runTest {
        val manager = runningPair()
        val before = manager.state.value.copy(imported = null)
        val beta = before.nodes.last().id
        val ready = CompletableDeferred<Unit>()
        coEvery { proxy.awaitReady(any()) } coAnswers { ready.await() }
        manager.select(beta)
        testScheduler.runCurrent()
        assertEquals(before.copy(busy = true, switching = true, httpPort = null, socksPort = null), manager.state.value)
        assertEquals(legacyId, store.read().selectedId)
        assertEquals(stopCalls + startCalls, events)
        manager.select(legacyId)
        manager.testLatency()
        manager.stop()
        manager.add(link.replace("node.example.test", "ignored.example.test"))
        ready.complete(Unit)
        assertSettled(manager, before.copy(selectedId = beta))
        assertEquals(listOf("node.example.test", "beta.example.test"), startedAddresses)
        assertEquals(stopCalls + startCalls + "publish", events)
        assertEquals(beta, store.read().selectedId)
        manager.stop()
        testScheduler.runCurrent()
        val reopened = manager(seed = false)
        val stopped = saved.copy(nodes = before.nodes, selectedId = beta)
        assertSettled(reopened, stopped)
        events.clear()
        reopened.testLatency()
        assertSettled(reopened, stopped.copy(latencyMs = 27L))
        assertEquals("beta.example.test", startedAddresses.last())
        assertEquals(startCalls + "measure" + stopCalls, events)
    }

    @Test
    fun failedListenerRestoresPreviousCoreWithoutReleasingTheRoute() = runTest {
        val manager = runningPair()
        val before = manager.state.value.copy(imported = null)
        val bytes = file.readBytes()
        var attempts = 0
        coEvery { proxy.awaitReady(any()) } coAnswers {
            if (++attempts == 1) throw SocketTimeoutException(detail)
        }
        manager.select(before.nodes.last().id)
        assertSettled(manager, before.copy(error = XrayError.SWITCH_RESTORED))
        assertEquals(stopCalls + startCalls + stopCalls + startCalls + "publish", events)
        assertEquals(listOf("node.example.test", "beta.example.test", "node.example.test"), startedAddresses)
        assertTrue(bytes.contentEquals(file.readBytes()))
        assertTrue(running)
    }

    @Test
    fun failedSwitchPersistenceNeverPublishesTheCandidate() = runTest {
        val manager = runningPair()
        val before = manager.state.value.copy(imported = null)
        rejectWrite = true
        manager.select(before.nodes.last().id)
        assertSettled(manager, before.copy(error = XrayError.SWITCH_RESTORED))
        assertEquals(stopCalls + startCalls + stopCalls + startCalls + "publish", events)
        assertEquals(legacyId, store.read().selectedId)
        assertEquals("node.example.test", startedAddresses.last())
    }

    @Test
    fun failedSwitchPublicationLeavesOriginalCiphertextEvenWhenSubsequentWritesFail() = runTest {
        var publications = 0
        val manager = runningPair {
            if (it != null && ++publications == 2) {
                rejectWrite = true
                throw IOException(detail)
            }
        }
        val before = manager.state.value.copy(imported = null)
        val original = file.readBytes()
        manager.select(before.nodes.last().id)
        assertSettled(manager, before.copy(error = XrayError.SWITCH_RESTORED))
        assertTrue(original.contentEquals(file.readBytes()))
        assertEquals(stopCalls + startCalls + "publish" + stopCalls + startCalls + "publish", events)
        assertEquals(legacyId, store.read().selectedId)
        assertEquals("node.example.test", startedAddresses.last())
    }

    @Test
    fun bothStartsRejectedReleasesOnlyAfterRestorationFails() = runTest {
        val manager = runningPair()
        val nodes = manager.state.value.nodes
        reply = { if (it == "runXray") nativeError else null }
        manager.select(nodes.last().id)
        assertSettled(manager, saved.copy(nodes = nodes, error = XrayError.SWITCH_FAILED))
        assertEquals(stopCalls + "runXray" + stopCalls + "runXray" + stopCalls + "release", events)
        assertEquals(legacyId, store.read().selectedId)
        assertFalse(running)
    }

    @Test
    fun failedStopKeepsTheConfirmedOldListenerAndNeverRunsAnotherCore() = runTest {
        val manager = runningPair()
        val nodes = manager.state.value.nodes
        reply = { if (it == "stopXray") nativeError else null }
        manager.select(nodes.last().id)
        assertSettled(manager, active.copy(nodes = nodes, error = XrayError.STOP))
        assertEquals(listOf("stopXray", "getXrayState"), events)
        assertEquals(legacyId, store.read().selectedId)
        assertTrue(running)
        reply = { null }
        manager.stop()
        assertSettled(manager, saved.copy(nodes = nodes))
        assertFalse(running)
    }

    @Test
    fun unresponsiveOldListenerReleasesRouteAndAllowsRetryingCleanup() = runTest {
        val manager = runningPair()
        val nodes = manager.state.value.nodes
        reply = { if (it == "stopXray") nativeError else null }
        coEvery { proxy.awaitReady(any()) } throws SocketTimeoutException(detail)
        manager.select(nodes.last().id)
        val stopped = saved.copy(nodes = nodes)
        assertSettled(manager, stopped.copy(error = XrayError.SWITCH_FAILED))
        assertEquals(listOf("stopXray", "getXrayState", "release"), events)
        reply = { null }
        manager.stop()
        assertSettled(manager, stopped)
        assertFalse(running)
        assertEquals(stopCalls, events.takeLast(2))
    }

    @Test
    fun unconfirmedStopBlocksFutureStartAndProbeUntilCleanupIsVerified() = runTest {
        val manager = runningPair()
        val nodes = manager.state.value.nodes
        reply = { nativeError }
        manager.select(nodes.last().id)
        val stopped = saved.copy(nodes = nodes)
        assertSettled(manager, stopped.copy(error = XrayError.SWITCH_FAILED))
        assertEquals(listOf("stopXray", "getXrayState", "release"), events)
        assertEquals(legacyId, store.read().selectedId)
        manager.start()
        assertSettled(manager, stopped.copy(error = XrayError.STOP))
        manager.testLatency()
        assertSettled(manager, stopped.copy(error = XrayError.STOP))
        manager.testAll()
        assertSettled(manager, stopped.copy(error = XrayError.STOP))
        assertFalse("runXray" in events || "measure" in events)
        reply = { null }
        manager.start()
        assertSettled(manager, active.copy(nodes = nodes))
        assertEquals(listOf("node.example.test", "node.example.test"), startedAddresses)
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
    fun runningBatchDoesNotSwitchPublishPersistOrOverlapAndRetainsRoutesOnPartialFailure() = runTest {
        val manager = runningPair()
        manager.add((1..4).joinToString("\n") { betaLink.replace("beta.example", "edge$it.example") })
        testScheduler.runCurrent()
        val before = manager.state.value.copy(imported = null)
        val ids = before.nodes.map { it.id }
        assertEquals(6, ids.size)
        assertEquals(5, before.nodes.count { it.name == "Beta" })
        val disk = file.readBytes()
        val next = CompletableDeferred<Unit>()
        var runs = 0
        batch = { requested ->
            assertEquals(ids, requested)
            runs++
            flow {
                emit(intArrayOf(0, 186, XrayCore.TIMED_OUT, XrayCore.FAILED, 19))
                next.await()
                throw IOException(detail)
            }
        }
        manager.testAll()
        manager.testAll()
        assertTrue(manager.state.value.testingAll)
        testScheduler.runCurrent()
        val partial = mapOf(
            ids[0] to XrayLatency.Measured(0), ids[1] to XrayLatency.Measured(186),
            ids[2] to XrayLatency.Timeout, ids[3] to XrayLatency.Failed, ids[4] to XrayLatency.Measured(19)
        )
        assertSettled(manager, before.copy(busy = true, testing = true, testingAll = true, latencies = partial))
        manager.select(ids[1])
        manager.testLatency()
        manager.stop()
        manager.testAll()
        next.complete(Unit)
        assertSettled(manager, before.copy(latencies = partial + (ids[5] to XrayLatency.Failed)))
        assertEquals(1, runs)
        assertTrue(running)
        assertTrue(events.isEmpty())
        assertTrue(disk.contentEquals(file.readBytes()))
        batch = { flowOf(intArrayOf(12, 23, 34, 45, 56), intArrayOf(67)) }
        manager.testAll()
        assertTrue(manager.state.value.latencies.isEmpty())
        testScheduler.runCurrent()
        assertEquals(listOf(12L, 23L, 34L, 45L, 56L, 67L).map { XrayLatency.Measured(it) },
            ids.map { manager.state.value.latencies[it] })
        assertTrue(events.isEmpty())
        assertEquals(legacyId, store.read().selectedId)
    }

    @Test
    fun stoppedBatchKeepsSelectionAcrossTestsAndInvalidatesOnlyEditedNodes() = runTest {
        val manager = manager()
        manager.add(betaLink)
        testScheduler.runCurrent()
        val beta = manager.state.value.nodes.last().id
        manager.select(beta)
        testScheduler.runCurrent()
        val before = manager.state.value
        val disk = file.readBytes()
        batch = { flowOf(intArrayOf(48, 36)) }
        manager.testAll()
        val measured = mapOf(legacyId to XrayLatency.Measured(48), beta to XrayLatency.Measured(36))
        assertSettled(manager, before.copy(latencies = measured))
        assertTrue(events.isEmpty())
        assertTrue(disk.contentEquals(file.readBytes()))
        assertSettled(manager(seed = false), before)
        manager.add(link.replace("node.example", "west.example") + "#West")
        testScheduler.runCurrent()
        assertEquals(measured, manager.state.value.latencies)
        manager.select(legacyId)
        testScheduler.runCurrent()
        assertEquals(measured, manager.state.value.latencies)
        rejectWrite = true
        manager.replace(legacyId, "$link#Renamed")
        testScheduler.runCurrent()
        assertEquals(measured, manager.state.value.latencies)
        rejectWrite = false
        manager.replace(legacyId, link.replace("node.example", "new.example") + "#Alpha")
        testScheduler.runCurrent()
        assertEquals(measured - legacyId, manager.state.value.latencies)
        manager.select(beta)
        testScheduler.runCurrent()
        manager.delete(beta)
        testScheduler.runCurrent()
        assertTrue(manager.state.value.latencies.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun suspensionBeforeDispatchOrDuringBatchReleasesRunningProxyAndRequiresNewTap() = runTest {
        val manager = runningPair()
        val stopped = saved.copy(nodes = manager.state.value.nodes)
        manager.testAll()
        launch(start = CoroutineStart.UNDISPATCHED) { manager.setSuspended(true) }.join()
        assertSettled(manager, stopped)
        assertEquals(listOf("release") + stopCalls, events)
        manager.setSuspended(false)
        manager.start()
        testScheduler.runCurrent()
        events.clear()
        batch = { flow { events += "probe"; awaitCancellation() } }
        manager.testAll()
        testScheduler.runCurrent()
        manager.setSuspended(true)
        assertSettled(manager, stopped)
        manager.setSuspended(false)
        testScheduler.runCurrent()
        assertEquals(listOf("probe", "release") + stopCalls, events)
        assertFalse(running)
    }

    @Test
    fun cancelledBatchDropsBusyStateAndDetachesWithoutStartingTheCore() = runTest {
        val manager = manager()
        var released = false
        batch = {
            flow {
                try {
                    awaitCancellation()
                } finally {
                    released = true
                }
            }
        }
        manager.testAll()
        testScheduler.runCurrent()
        coroutineContext[Job]!!.children.single().cancel()
        assertSettled(manager, saved)
        assertTrue(released)
        batch = { flowOf(intArrayOf(49)) }
        manager.testAll()
        assertSettled(manager, saved.copy(latencies = mapOf(legacyId to XrayLatency.Measured(49))))
        assertTrue(events.isEmpty())
    }

    @Test
    fun temporaryProbeDropsOverlappingActionsWithoutPublishing() = runTest {
        val manager = manager()
        manager.testLatency()
        manager.testLatency()
        manager.start()
        manager.delete(legacyId)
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
