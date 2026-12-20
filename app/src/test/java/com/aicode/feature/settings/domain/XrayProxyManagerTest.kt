package com.aicode.feature.settings.domain

import androidx.lifecycle.ViewModelStore
import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.core.net.ModelHttpRequest
import com.aicode.core.net.ModelTraffic
import com.aicode.core.net.NetworkStatus
import com.aicode.core.net.RouteEventListener
import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.data.repository.StreamRecoverySettings
import com.aicode.feature.settings.data.remote.XrayCore
import com.aicode.feature.settings.data.remote.XrayProbe
import com.aicode.feature.settings.data.remote.XrayProbeUpdate
import com.aicode.feature.settings.data.remote.XrayProbeUpdate.Batch
import com.aicode.feature.settings.data.remote.XrayProbeUpdate.Progress
import com.aicode.feature.settings.data.repository.ProxyConfig
import com.aicode.feature.settings.data.repository.ProxySettingsRepository
import com.aicode.feature.settings.data.repository.XrayNodeStore
import com.aicode.feature.settings.data.repository.XrayRuntimeSettings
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
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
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
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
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
    private var duringWrite: () -> Unit = {}
    private val store by lazy {
        XrayNodeStore(file, encrypt = {
            duringWrite()
            if (rejectWrite) throw IOException(detail)
            it.reversedArray()
        }, decrypt = { it.reversedArray() })
    }

    private fun fixtureProxy() = mockk<LoopbackProxy> {
        every { httpPort } returns 18080
        every { socksPort } returns 11080
        every { username } returns "fixture"
        every { password } returns "fixture-local-only"
        coEvery { awaitReady(any()) } returns Unit
    }
    private var proxy = fixtureProxy()
    private val legacyId = UUID(0, 0).toString()
    private val saved = XrayState(nodes = listOf(XrayNodeOption(legacyId, "Alpha")), selectedId = legacyId)
    private val active = saved.copy(running = true, httpPort = proxy.httpPort, socksPort = proxy.socksPort)
    private val events = mutableListOf<String>()
    private val healthLogs = mutableListOf<String>()
    private val startedAddresses = mutableListOf<String>()
    private val betaLink = link.replace("node.example.test", "beta.example.test") + "#Beta"
    private val startCalls = listOf("runXray", "getXrayState")
    private val stopCalls = listOf("stopXray", "getXrayState")
    private var running = false
    private var reply: (String) -> String? = { null }
    private val probeTargets = mutableListOf<XrayProbe>()
    private var probe: suspend () -> Long = { 27L }
    private var batch: (List<String>) -> Flow<XrayProbeUpdate> = { throw AssertionError("Unexpected batch probe") }

    @Before
    fun stubPorts() {
        mockkObject(LoopbackProxy.Companion)
        every { LoopbackProxy.allocate() } returns proxy
    }

    private fun captureHealthLogs() {
        mockkObject(FileLogger)
        every { FileLogger.i("XrayHealth", capture(healthLogs)) } returns Unit
    }

    @After
    fun restorePorts() {
        unmockkObject(LoopbackProxy.Companion, FileLogger)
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

    private fun TestScope.manager(
        seed: Boolean = true,
        network: MutableStateFlow<NetworkStatus.Snapshot>? = null,
        protect: (Boolean?) -> Unit = {},
        probeBackup: suspend (String) -> Boolean = { false },
        settings: XrayRuntimeSettings? = null,
        blockRoute: () -> Unit = {},
        traffic: ModelTraffic = ModelTraffic(),
        checks: Flow<StreamRecoverySettings>? = null,
        onPublish: (LoopbackProxy?) -> Unit = {}
    ): XrayProxyManager {
        if (seed) file.writeBytes("$link#Alpha".encodeToByteArray().reversedArray())
        return XrayProxyManager(
            store = store,
            core = XrayCore(::invokeCore),
            scope = if (network == null) this else backgroundScope,
            publish = {
                assertTrue(it == null || it === proxy)
                events += if (it == null) "release" else "publish"
                onPublish(it)
            },
            measure = { route, _, target ->
                assertTrue(route === proxy)
                probeTargets += target
                events += "measure"
                probe()
            },
            measureAll = { ids -> batch(ids) },
            network = network,
            protect = protect,
            probeBackup = probeBackup,
            settings = settings,
            blockRoute = blockRoute, traffic = traffic, failureSettings = checks
        ).also { testScheduler.runCurrent() }
    }

    @Test
    fun modelFailuresCoalesceAndOnlyProbeWhenBothChecksEnabled() = runTest {
        captureHealthLogs()
        val traffic = ModelTraffic { testScheduler.currentTime * 1_000_000 }
        val preferences = MutableStateFlow(StreamRecoverySettings())
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), traffic = traffic, checks = preferences)
        manager.start()
        assertSettled(manager, active)
        events.clear()
        repeat(5) { traffic.report(proxy, null) }
        testScheduler.runCurrent()
        assertEquals(listOf("getXrayState"), events)
        assertTrue(healthLogs.single().contains("trigger=MODEL_FAILURE health=NORMAL local=OK route=DISABLED"))
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(10_000)
        repeat(4) { traffic.report(proxy, null) }
        testScheduler.runCurrent()
        assertEquals(listOf(XrayProbe.ROUTE), probeTargets)
        assertEquals(2, healthLogs.size)
        assertTrue(healthLogs.last().contains("trigger=MODEL_FAILURE health=NORMAL local=OK route=OK"))
        preferences.value = preferences.value.copy(checkProxy = false)
        testScheduler.advanceTimeBy(10_000)
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        assertEquals(1, probeTargets.size)
        manager.stop()
        testScheduler.runCurrent()
        preferences.value = StreamRecoverySettings()
        testScheduler.advanceTimeBy(20_000)
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        assertFalse(manager.state.value.running)
        assertEquals(1, probeTargets.size)
        assertEquals(2, healthLogs.size)
    }

    @Test
    fun resetAfterModelGatewayErrorDoesNotStartLocalOrRouteChecks() = runTest {
        val previous = AppProxy.embedded
        val traffic = ModelTraffic { testScheduler.currentTime * 1_000_000 }
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), traffic = traffic) {
            AppProxy.embedded = it
        }
        val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(LoopbackProxy.HOST, proxy.socksPort))
        every { proxy.socks } returns socks
        val request = Request.Builder().url(XrayProbe.ROUTE.url).tag(ModelHttpRequest::class.java, ModelHttpRequest).build()
        val address = InetSocketAddress.createUnresolved(request.url.host, request.url.port)
        val client = OkHttpClient()
        fun resetAfterHeaders(code: Int) {
            val call = client.newCall(request)
            val listener = RouteEventListener(traffic)
            listener.callStart(call)
            listener.connectStart(call, address, socks)
            listener.responseHeadersEnd(call, Response.Builder().request(request).protocol(Protocol.HTTP_2)
                .code(code).message(detail).build())
            listener.callFailed(call, SocketException("connection reset"))
            testScheduler.runCurrent()
        }
        try {
            startWithBackup(manager)
            events.clear()
            resetAfterHeaders(502)
            resetAfterHeaders(503)
            assertTrue(events.isEmpty())
            resetAfterHeaders(200)
            assertEquals(listOf("getXrayState", "measure"), events)
            assertEquals(listOf(XrayProbe.ROUTE), probeTargets)
            assertEquals(legacyId, manager.state.value.selectedId)
        } finally {
            AppProxy.embedded = previous
        }
    }

    @Test
    fun modelFailureQueuedBehindBatchIsDiscardedOnNetworkChange() = runTest {
        captureHealthLogs()
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val traffic = ModelTraffic()
        val manager = manager(network = network, traffic = traffic)
        manager.start()
        assertSettled(manager, active)
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        val batchDone = CompletableDeferred<Unit>()
        batch = { flow { batchDone.await(); emit(Batch(0, intArrayOf(32))) } }
        manager.testAll()
        testScheduler.runCurrent()
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        network.value = network.value.copy(networkGeneration = 1L)
        testScheduler.runCurrent()
        batchDone.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(healthLogs.isEmpty())
        assertTrue(probeTargets.isEmpty())
        testScheduler.advanceTimeBy(1_200L)
        testScheduler.runCurrent()
        assertEquals(listOf(XrayProbe.ROUTE), probeTargets)
        assertTrue(healthLogs.single().contains("trigger=NETWORK health=NORMAL local=OK route=OK"))
    }

    @Test
    fun disablingModelChecksInvalidatesPendingLocalAndExternalResultsButKeepsPeriodicChecks() = runTest {
        captureHealthLogs()
        val traffic = ModelTraffic { testScheduler.currentTime * 1_000_000 }
        val preferences = MutableStateFlow(StreamRecoverySettings())
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), traffic = traffic, checks = preferences)
        manager.start()
        assertSettled(manager, active)
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        val localDone = CompletableDeferred<Unit>()
        coEvery { proxy.awaitReady(any()) } coAnswers { localDone.await() }
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        preferences.value = preferences.value.copy(checkProxy = false)
        testScheduler.runCurrent()
        preferences.value = preferences.value.copy(checkProxy = true)
        testScheduler.runCurrent()
        localDone.complete(Unit)
        assertSettled(manager, active.copy(routeChecks = true))
        assertTrue(probeTargets.isEmpty())
        assertTrue(healthLogs.single().contains("local=CANCELLED route=NOT_CHECKED"))

        val externalDone = CompletableDeferred<Long>()
        probe = { withContext(NonCancellable) { externalDone.await() } }
        testScheduler.advanceTimeBy(10_000L)
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        assertEquals(XrayHealth.CHECKING, manager.state.value.health)
        preferences.value = preferences.value.copy(checkProxy = false)
        testScheduler.runCurrent()
        externalDone.completeExceptionally(IOException(detail))
        assertSettled(manager, active.copy(routeChecks = true))
        assertTrue(healthLogs.last().contains("local=OK route=CANCELLED"))
        assertTrue(healthLogs.last().contains("routeFailures=0"))
        probe = { 23L }
        testScheduler.advanceTimeBy(30_000L)
        testScheduler.runCurrent()
        assertTrue(healthLogs.last().contains("trigger=TICK health=NORMAL local=OK route=NOT_CHECKED"))
        testScheduler.advanceTimeBy(90_000L)
        testScheduler.runCurrent()
        assertEquals(listOf(XrayProbe.ROUTE, XrayProbe.ROUTE), probeTargets)
        assertTrue(healthLogs.last().contains("trigger=TICK health=NORMAL local=OK route=OK"))
    }

    @Test
    fun lateRouteFailureAndSuccessCannotChangeHealthOnANewNetwork() = runTest {
        captureHealthLogs()
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val traffic = ModelTraffic()
        val manager = manager(network = network, traffic = traffic)
        manager.start()
        assertSettled(manager, active)
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        val lateFailure = CompletableDeferred<Long>()
        probe = { lateFailure.await() }
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        assertEquals(XrayHealth.CHECKING, manager.state.value.health)
        network.value = network.value.copy(networkGeneration = 1L)
        lateFailure.completeExceptionally(IOException(detail))
        assertSettled(manager, active.copy(routeChecks = true))
        assertTrue(healthLogs.single().contains("local=OK route=STALE"))
        assertTrue(healthLogs.single().contains("routeFailures=0"))

        probe = { throw IOException(detail) }
        testScheduler.advanceTimeBy(1_200L)
        assertSettled(manager, active.copy(routeChecks = true, health = XrayHealth.DEGRADED))
        assertTrue(healthLogs.last().contains("routeFailures=1"))
        val lateSuccess = CompletableDeferred<Long>()
        probe = { lateSuccess.await() }
        manager.retry()
        testScheduler.runCurrent()
        assertEquals(XrayHealth.CHECKING, manager.state.value.health)
        network.value = network.value.copy(recoveryVersion = 1L)
        lateSuccess.complete(15L)
        assertSettled(manager, active.copy(routeChecks = true, health = XrayHealth.DEGRADED))
        assertTrue(healthLogs.last().contains("local=OK route=STALE"))
        probe = { 24L }
        testScheduler.advanceTimeBy(1_200L)
        assertSettled(manager, active.copy(routeChecks = true))
        assertTrue(healthLogs.last().contains("trigger=NETWORK health=NORMAL local=OK route=OK"))
        assertEquals(List(4) { XrayProbe.ROUTE }, probeTargets)
    }

    private fun TestScope.startWithBackup(manager: XrayProxyManager): String {
        manager.add(betaLink)
        testScheduler.runCurrent()
        val backup = manager.state.value.nodes.last().id
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(backup)
        testScheduler.runCurrent()
        manager.start()
        testScheduler.runCurrent()
        assertEquals(backup, manager.state.value.backupId)
        return backup
    }

    @Test
    fun disablingRouteChecksRejectsLateThirdFailureAndResetsTheStreak() = runTest {
        captureHealthLogs()
        val traffic = ModelTraffic { testScheduler.currentTime * 1_000_000 }
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), traffic = traffic, probeBackup = {
            throw AssertionError("Unexpected backup probe")
        })
        startWithBackup(manager)
        val late = CompletableDeferred<Long>()
        probe = {
            if (probeTargets.size == 3) withContext(NonCancellable) { late.await() }
            else throw IOException(detail)
        }
        traffic.report(proxy, null)
        testScheduler.advanceTimeBy(30_000L)
        testScheduler.runCurrent()
        assertEquals(XrayHealth.CHECKING, manager.state.value.health)
        manager.setRouteChecks(false)
        late.completeExceptionally(IOException(detail))
        testScheduler.runCurrent()
        assertTrue(healthLogs.last().contains("local=OK route=CANCELLED backup=NOT_CHECKED"))
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        assertEquals(3, probeTargets.size)
        assertTrue(healthLogs.last().contains("trigger=MODEL_FAILURE health=NORMAL local=OK route=DISABLED"))
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.retry()
        testScheduler.runCurrent()
        assertTrue(healthLogs.last().contains("routeFailures=1"))
        assertEquals(legacyId, manager.state.value.selectedId)
        assertTrue("stopXray" !in events)
    }

    @Test
    fun lateVerifiedBackupIsDiscardedOnNetworkChangeAndDisablingRouteChecks() = runTest {
        captureHealthLogs()
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        var verified = CompletableDeferred<Boolean>()
        var checks = 0
        val manager = manager(network = network, probeBackup = {
            checks++
            withContext(NonCancellable) { verified.await() }
        })
        val backup = startWithBackup(manager)
        probe = { throw IOException(detail) }
        manager.retry()
        testScheduler.advanceTimeBy(30_000L)
        testScheduler.runCurrent()
        assertEquals(1, checks)
        assertEquals(3, probeTargets.size)
        network.value = network.value.copy(networkGeneration = 1L)
        verified.complete(true)
        testScheduler.runCurrent()
        assertTrue(healthLogs.last().contains("local=OK route=FAILED backup=STALE switch=NOT_ATTEMPTED"))
        assertEquals(legacyId, manager.state.value.selectedId)
        verified = CompletableDeferred()
        testScheduler.advanceTimeBy(31_200L)
        testScheduler.runCurrent()
        assertEquals(2, checks)
        assertEquals(6, probeTargets.size)
        manager.setRouteChecks(false)
        testScheduler.runCurrent()
        verified.complete(true)
        testScheduler.runCurrent()
        assertTrue(healthLogs.last().contains("local=OK route=FAILED backup=CANCELLED switch=NOT_ATTEMPTED"))
        assertFalse(manager.state.value.routeChecks)
        assertEquals(XrayHealth.NORMAL, manager.state.value.health)
        testScheduler.advanceTimeBy(180_000L)
        assertEquals(6, probeTargets.size)
        assertEquals(2, checks)
        assertEquals(legacyId, store.read().selectedId)
        assertEquals(backup, store.read().backupId)
        assertTrue("stopXray" !in events)
    }

    @Test
    fun manualSelectionSupersedesPendingFaultAndLatePrimaryFailure() = runTest {
        captureHealthLogs()
        val traffic = ModelTraffic { testScheduler.currentTime * 1_000_000 }
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), traffic = traffic)
        val backup = startWithBackup(manager)
        val returned = CompletableDeferred<Long>()
        probe = { withContext(NonCancellable) { returned.await() } }
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        assertEquals(XrayHealth.CHECKING, manager.state.value.health)
        testScheduler.advanceTimeBy(10_000L)
        repeat(3) { traffic.report(proxy, null) }
        manager.select(backup)
        testScheduler.runCurrent()
        val old = proxy
        proxy = fixtureProxy()
        every { LoopbackProxy.allocate() } returns proxy
        returned.completeExceptionally(IOException(detail))
        testScheduler.runCurrent()
        traffic.report(old, null)
        testScheduler.runCurrent()
        assertTrue(healthLogs.single().contains("local=OK route=CANCELLED"))
        assertEquals(listOf(XrayProbe.ROUTE), probeTargets)
        assertEquals(backup, manager.state.value.selectedId)
        assertEquals(XrayHealth.NORMAL, manager.state.value.health)
        assertEquals(1, events.count { it == "stopXray" })
        probe = { 29L }
        traffic.report(proxy, null)
        testScheduler.runCurrent()
        assertEquals(2, probeTargets.size)
        assertTrue(healthLogs.last().contains("trigger=MODEL_FAILURE health=NORMAL local=OK route=OK"))
    }

    @Test
    fun invalidProbeResponsesBreakFailureStreakAndHealthLogsContainOnlySafeFields() = runTest {
        captureHealthLogs()
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), probeBackup = {
            throw AssertionError("Unexpected backup probe")
        })
        val backup = startWithBackup(manager)
        val outage = IOException(detail)
        val response = ProtocolException("$detail $link")
        val failures = listOf(outage, outage, response, response, response, outage, outage)
        for (error in failures) {
            probe = { throw error }
            manager.retry()
            testScheduler.runCurrent()
            assertEquals(XrayHealth.DEGRADED, manager.state.value.health)
            if (error is ProtocolException) {
                assertTrue(healthLogs.last().contains("local=OK route=BAD_RESPONSE"))
                assertTrue(healthLogs.last().contains("routeFailures=0"))
            }
        }
        running = false
        manager.retry()
        testScheduler.runCurrent()
        assertTrue(healthLogs.last().contains("health=CHECKING local=FAILED route=NOT_CHECKED"))
        assertEquals(failures.size, probeTargets.size)
        assertEquals(legacyId, store.read().selectedId)
        assertEquals(backup, store.read().backupId)
        assertTrue("stopXray" !in events)
        val fields = Regex("trigger=[A-Z_]+ health=[A-Z_]+ local=[A-Z_]+ route=[A-Z_]+ backup=[A-Z_]+ " +
            "switch=[A-Z_]+ localFailures=[0-9]+ routeFailures=[0-9]+ restarts=[0-9]+ elapsedMs=[0-9]+")
        assertEquals(failures.size + 1, healthLogs.size)
        assertTrue(healthLogs.all { fields.matches(it) })
    }

    @Test
    fun independentChecksRequireIdleRouteAndVerifiedBackupBeforeSwitching() = runTest {
        captureHealthLogs()
        val traffic = ModelTraffic { testScheduler.currentTime * 1_000_000 }
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), traffic = traffic, probeBackup = { true })
        manager.start()
        assertSettled(manager, active)
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        probe = { throw SSLHandshakeException("connection closed") }
        traffic.report(proxy, null)
        testScheduler.advanceTimeBy(31_000)
        assertEquals(3, probeTargets.size)
        assertEquals(XrayHealth.DEGRADED, manager.state.value.health)
        assertEquals(0, events.count { it == "stopXray" })
        manager.add(betaLink)
        testScheduler.runCurrent()
        val beta = manager.state.value.nodes.last().id
        manager.setBackup(beta)
        testScheduler.runCurrent()
        val token = Any()
        traffic.enter(proxy, token)
        traffic.report(proxy, null)
        testScheduler.advanceTimeBy(31_000)
        assertEquals(legacyId, manager.state.value.selectedId)
        assertEquals(0, events.count { it == "stopXray" })
        assertTrue(healthLogs.last().contains("local=OK route=FAILED backup=OK switch=DEFERRED_ACTIVE"))
        traffic.leave(token)
        testScheduler.advanceTimeBy(15_000)
        assertEquals(beta, manager.state.value.selectedId)
        assertEquals(1, events.count { it == "stopXray" })
        assertTrue(healthLogs.last().contains("health=NORMAL local=OK route=FAILED backup=OK switch=SWITCHED"))
    }

    private fun TestScope.advanceUntil(timeoutMillis: Long, condition: () -> Boolean) {
        var elapsed = 0L
        while (!condition() && elapsed < timeoutMillis) {
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            elapsed += 1_000
        }
        assertTrue("Condition was not reached within $timeoutMillis ms", condition())
    }

    private fun TestScope.assertSettled(manager: XrayProxyManager, expected: XrayState) {
        testScheduler.runCurrent()
        val actual = manager.state.value
        val text = actual.toString()
        assertFalse(listOf("vless://", id, key, proxy.password, detail).any { it in text })
        assertEquals(expected, actual)
    }

    @Test
    fun deletingOtherNodesWhileRunningKeepsTheLiveRouteAndItsMeasurements() = runTest {
        val manager = manager()
        manager.add(betaLink)
        testScheduler.runCurrent()
        val beta = manager.state.value.nodes.last().id
        manager.start()
        testScheduler.runCurrent()
        batch = { flowOf(Batch(0, intArrayOf(27, 31))) }
        manager.testAll()
        testScheduler.runCurrent()
        manager.testLatency()
        testScheduler.runCurrent()
        val before = events.toList()
        manager.delete(beta)
        assertSettled(manager, active.copy(latencyMs = 27L, latencies = mapOf(legacyId to XrayLatency.Measured(27L))))
        assertEquals(listOf(legacyId), store.read().nodes.map { it.id })
        assertEquals(legacyId, store.read().selectedId)
        manager.delete(legacyId)
        testScheduler.runCurrent()
        assertEquals(legacyId, store.read().selectedId)
        assertTrue(manager.state.value.running)
        assertEquals(before, events)
    }

    @Test
    fun batchDeleteProtectsTheLiveNodeAndOnlyPrunesCommittedMeasurements() = runTest {
        val manager = runningPair()
        manager.add(betaLink.replace("beta.example", "gamma.example"))
        testScheduler.runCurrent()
        val (a, b, c) = manager.state.value.nodes
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(b.id)
        testScheduler.runCurrent()
        batch = { flowOf(Batch(0, intArrayOf(27, 32, 36))) }
        manager.testAll()
        testScheduler.runCurrent()
        manager.testLatency()
        testScheduler.runCurrent()
        val before = manager.state.value
        val disk = file.readBytes()
        val calls = events.toList()
        manager.deleteNodes(setOf(b.id, a.id))
        assertSettled(manager, before)
        assertTrue(disk.contentEquals(file.readBytes()))
        rejectWrite = true
        manager.deleteNodes(setOf(b.id, c.id))
        assertSettled(manager, before.copy(error = XrayError.STORAGE))
        assertTrue(disk.contentEquals(file.readBytes()))
        rejectWrite = false
        val targets = mutableSetOf(b.id, c.id)
        manager.deleteNodes(targets)
        targets.clear()
        assertSettled(manager, before.copy(nodes = listOf(a.copy(label = a.name)), backupId = null,
            latencies = mapOf(a.id to XrayLatency.Measured(27))))
        assertEquals(listOf(a.id), store.read().nodes.map { it.id })
        assertEquals(calls, events)
        assertTrue(running)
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
    fun failedStopBlocksDeletingTheOriginalNodeEvenAfterSelectionChanges() = runTest {
        val manager = runningPair()
        val nodes = manager.state.value.nodes
        reply = { nativeError }
        manager.stop()
        testScheduler.runCurrent()
        assertTrue(running)
        assertFalse(manager.state.value.running)
        manager.select(nodes.last().id)
        testScheduler.runCurrent()
        assertEquals(nodes.last().id, manager.state.value.selectedId)
        val disk = file.readBytes()
        manager.deleteNodes(nodes.map { it.id }.toSet())
        testScheduler.runCurrent()
        assertEquals(XrayError.STOP, manager.state.value.error)
        assertEquals(nodes, manager.state.value.nodes)
        assertTrue(disk.contentEquals(file.readBytes()))
        reply = { null }
        manager.stop()
        testScheduler.runCurrent()
        assertFalse(running)
        manager.deleteNodes(nodes.map { it.id }.toSet())
        assertSettled(manager, XrayState())
        assertFalse(store.exists())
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
                emit(Batch(0, intArrayOf(0, 186, XrayCore.TIMED_OUT, XrayCore.FAILED, XrayCore.BAD_RESPONSE)))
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
            ids[2] to XrayLatency.Timeout, ids[3] to XrayLatency.Failed, ids[4] to XrayLatency.BadResponse
        )
        assertSettled(manager, before.copy(busy = true, testing = true, testingAll = true, latencies = partial))
        manager.select(ids[1])
        manager.deleteNodes(ids.drop(1).toSet())
        manager.testLatency()
        manager.stop()
        manager.testAll()
        next.complete(Unit)
        assertSettled(manager, before.copy(latencies = partial + (ids[5] to XrayLatency.Unavailable),
            error = XrayError.BATCH_INCOMPLETE))
        assertEquals(1, runs)
        assertTrue(running)
        assertTrue(events.isEmpty())
        assertTrue(disk.contentEquals(file.readBytes()))
        batch = { flowOf(Batch(0, intArrayOf(12, 23, 34, 45, 56)), Batch(5, intArrayOf(67))) }
        manager.testAll()
        assertTrue(manager.state.value.latencies.isEmpty())
        testScheduler.runCurrent()
        assertEquals(listOf(12L, 23L, 34L, 45L, 56L, 67L).map { XrayLatency.Measured(it) },
            ids.map { manager.state.value.latencies[it] })
        assertTrue(events.isEmpty())
        assertEquals(legacyId, store.read().selectedId)
    }

    @Test
    fun outOfOrderProgressIsProvisionalUntilTheCoreConfirmsShutdown() = runTest {
        val manager = runningPair()
        val before = manager.state.value.copy(imported = null)
        val (a, b) = before.nodes
        for (confirmed in listOf(false, true)) {
            val ready = CompletableDeferred<Unit>()
            batch = { flow {
                emit(Progress(1, 42))
                ready.await()
                if (!confirmed) throw IOException(detail)
                emit(Batch(0, intArrayOf(XrayCore.INTERRUPTED, 42)))
            } }
            manager.testAll()
            assertSettled(manager, before.copy(busy = true, testing = true, testingAll = true,
                pendingLatencies = mapOf(b.id to XrayLatency.Measured(42))))
            ready.complete(Unit)
            if (confirmed) {
                assertSettled(manager, before.copy(latencies = mapOf(a.id to XrayLatency.Interrupted,
                    b.id to XrayLatency.Measured(42))))
            } else {
                assertSettled(manager, before.copy(error = XrayError.BATCH_INCOMPLETE,
                    latencies = mapOf(a.id to XrayLatency.Unavailable, b.id to XrayLatency.Unavailable)))
            }
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun offlineOrBlockedNetworkDoesNotTestOrBlameAnyNode() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot(isOnline = false))
        val manager = manager(network = network)
        for (snapshot in listOf(network.value, NetworkStatus.Snapshot(blocked = true))) {
            network.value = snapshot
            manager.testAll()
            assertSettled(manager, saved.copy(error = XrayError.OFFLINE))
            manager.testLatency()
            assertSettled(manager, saved.copy(error = XrayError.OFFLINE))
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun temporaryProbeChecksTheOriginalNetworkBeforeMeasuringAndAfterCleanup() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network)
        coEvery { proxy.awaitReady(any()) } coAnswers { network.value = network.value.copy(isOnline = false) }
        manager.testLatency()
        assertSettled(manager, saved.copy(error = XrayError.NETWORK_CHANGED))
        assertEquals(startCalls + stopCalls, events)

        coEvery { proxy.awaitReady(any()) } returns Unit
        network.value = NetworkStatus.Snapshot(networkGeneration = 1)
        events.clear()
        probe = { network.value = network.value.copy(networkGeneration = 2); throw ConnectException() }
        manager.testLatency()
        testScheduler.advanceTimeBy(500)
        assertSettled(manager, saved.copy(error = XrayError.NETWORK_CHANGED))
        assertEquals(startCalls + "measure" + stopCalls, events)

        events.clear()
        probe = { 27L }
        reply = { method ->
            if (method == "stopXray") network.value = network.value.copy(networkGeneration = 3)
            null
        }
        manager.testLatency()
        assertSettled(manager, saved.copy(error = XrayError.NETWORK_CHANGED))
        assertEquals(startCalls + "measure" + stopCalls, events)
        assertFalse(running)
    }

    @Test
    fun changedNetworkDiscardsAllProgressAndIgnoresLateBatch() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network)
        val complete = CompletableDeferred<Unit>()
        batch = { flow {
            emit(Progress(0, 21))
            complete.await()
            emit(Batch(0, intArrayOf(21)))
        } }
        manager.testAll()
        testScheduler.runCurrent()
        assertEquals(mapOf(legacyId to XrayLatency.Measured(21)), manager.state.value.pendingLatencies)
        network.value = network.value.copy(networkGeneration = 1L)
        complete.complete(Unit)
        assertSettled(manager, saved.copy(error = XrayError.NETWORK_CHANGED))
        assertTrue(events.isEmpty())
    }

    @Test
    fun batchDiagnosticsOnlyContainOrdinalAndResultWithoutRawNodeOrException() = runTest {
        val logs = mutableListOf<String>()
        mockkObject(FileLogger)
        every { FileLogger.i("XrayProbe", capture(logs)) } returns Unit
        val manager = runningPair()
        batch = { flowOf(Batch(0, intArrayOf(XrayCore.START_FAILED, XrayCore.LISTENER_FAILED))) }
        manager.testAll()
        testScheduler.runCurrent()
        assertEquals(listOf(XrayLatency.CoreError, XrayLatency.ListenerError), manager.state.value.latencies.values.toList())
        assertEquals("node=1 result=CoreError", logs[0])
        assertEquals("node=2 result=ListenerError", logs[1])
        assertTrue(logs[2].matches(Regex("completed=2 total=2 error=null elapsedMs=[0-9]+")))
        batch = { flow { throw IOException(detail) } }
        manager.testAll()
        testScheduler.runCurrent()
        assertEquals(4, logs.size)
        assertTrue(logs.last().matches(Regex("completed=0 total=2 error=BATCH_INCOMPLETE elapsedMs=[0-9]+")))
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
        batch = { flowOf(Batch(0, intArrayOf(48, 36))) }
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
                    emit(Progress(0, 9))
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
        batch = { flowOf(Batch(0, intArrayOf(49))) }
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
        assertSettled(manager, active.copy(error = XrayError.PROBE, health = XrayHealth.DEGRADED))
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

    @Test
    fun restoreOnlyRunsOnceOnVisibleAndSkipsExplicitSystemStop() = runTest {
        val settings = mockk<XrayRuntimeSettings> {
            every { pending } returns true
            every { restoreOnOpen } returns true
            every { enhancedKeepalive } returns true
            every { routeChecks } returns false
            every { remember(any(), any()) } returns true
            every { userStopped() } returns false
        }
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network, settings = settings)
        testScheduler.advanceTimeBy(120_000L)
        assertTrue(events.isEmpty())
        manager.onAppVisible()
        manager.onAppVisible()
        assertSettled(manager, active.copy(restoreOnOpen = true, enhancedKeepalive = true))
        assertEquals(1, startedAddresses.size)
        manager.stop()
        testScheduler.runCurrent()
        events.clear()
        every { settings.userStopped() } returns true
        val stopped = manager(network = network, settings = settings)
        stopped.onAppVisible()
        testScheduler.runCurrent()
        assertEquals(listOf("release"), events)
        assertFalse(stopped.state.value.running)
    }

    @Test
    fun rapidNetworkChangesTriggerOneCheckWithoutRestartAndManualRetryIsExplicit() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network)
        manager.start()
        assertSettled(manager, active)
        events.clear()
        repeat(6) {
            network.value = network.value.copy(networkGeneration = it + 1L)
            testScheduler.advanceTimeBy(180L)
        }
        testScheduler.advanceTimeBy(2_000L)
        testScheduler.runCurrent()
        assertEquals(listOf("getXrayState"), events)
        probe = { throw IOException(detail) }
        manager.testLatency()
        assertSettled(manager, active.copy(health = XrayHealth.DEGRADED, error = XrayError.PROBE))
        probe = { 15L }
        manager.retry()
        assertSettled(manager, active.copy(latencyMs = 15L))
        assertEquals(2, events.count { it == "measure" })
        assertEquals(1, startedAddresses.size)
    }

    @Test
    fun listenerFailureRequiresConfirmationAndSwitchesToBlockedRouteDuringRepair() = runTest {
        var blocked = 0
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), blockRoute = { blocked++ })
        manager.start()
        assertSettled(manager, active)
        var calls = 0
        coEvery { proxy.awaitReady(any()) } coAnswers {
            if (++calls == 1 || calls == 3 || calls == 4) throw SocketTimeoutException(detail)
        }
        testScheduler.advanceTimeBy(32_000L)
        assertSettled(manager, active)
        assertEquals(0, blocked)
        testScheduler.advanceTimeBy(32_000L)
        assertSettled(manager, active)
        assertEquals(1, blocked)
        assertEquals(listOf("node.example.test", "node.example.test"), startedAddresses)
        assertTrue("release" !in events)
    }

    @Test
    fun stableRouteDoesNotRestartOrProbeExternallyForTwentyFourHours() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network)
        manager.start()
        assertSettled(manager, active)
        events.clear()
        startedAddresses.clear()

        testScheduler.advanceTimeBy(24 * 60 * 60 * 1_000L)
        testScheduler.runCurrent()

        assertSettled(manager, active)
        assertEquals(0, events.count { it == "runXray" })
        assertEquals(0, events.count { it == "measure" })
        assertTrue(events.count { it == "getXrayState" } >= 2_800)
        assertTrue(startedAddresses.isEmpty())
    }

    @Test
    fun failedAutomaticRecoveryExhaustsThreeAttemptsAndManualRetryRestoresOriginalNode() = runTest {
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()))
        manager.start()
        assertSettled(manager, active)
        events.clear()
        startedAddresses.clear()
        running = false
        reply = { if (it == "runXray") nativeError else null }

        testScheduler.advanceTimeBy(30_000)
        assertSettled(manager, active.copy(health = XrayHealth.CHECKING))
        assertEquals(0, events.count { it == "runXray" })
        testScheduler.advanceTimeBy(2_000)
        testScheduler.runCurrent()
        assertEquals(XrayHealth.RECOVERING, manager.state.value.health)
        assertEquals(1, events.count { it == "runXray" })
        testScheduler.advanceTimeBy(3_000)
        testScheduler.runCurrent()
        assertEquals(2, events.count { it == "runXray" })
        testScheduler.advanceTimeBy(9_999)
        testScheduler.runCurrent()
        assertEquals(XrayHealth.RECOVERING, manager.state.value.health)
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()

        val failed = manager.state.value
        assertTrue(failed.running)
        assertEquals(XrayHealth.FAILED, failed.health)
        assertEquals(3, events.count { it == "runXray" })
        assertTrue("release" !in events)
        assertTrue(startedAddresses.all { it == "node.example.test" })
        testScheduler.advanceTimeBy(3_600_000L)
        testScheduler.runCurrent()
        assertEquals(3, events.count { it == "runXray" })

        reply = { null }
        manager.retry()
        assertSettled(manager, active)
        assertEquals("node.example.test", startedAddresses.last())
        assertTrue("release" !in events)
    }

    @Test
    fun stopAndDisableChecksQueueBehindPreferenceWaitingForHealthCheck() = runTest {
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()))
        manager.start()
        testScheduler.runCurrent()
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        val ready = CompletableDeferred<Unit>()
        coEvery { proxy.awaitReady(any()) } coAnswers { ready.await() }
        events.clear()
        testScheduler.advanceTimeBy(30_000L)
        testScheduler.runCurrent()
        assertEquals(listOf("getXrayState"), events)
        manager.setEnhancedKeepalive(true)
        testScheduler.runCurrent()
        assertFalse(manager.state.value.busy)
        manager.setRouteChecks(false)
        manager.stop()
        manager.stop()
        ready.complete(Unit)
        assertSettled(manager, saved.copy(enhancedKeepalive = true))
        testScheduler.advanceTimeBy(300_000L)
        assertEquals(listOf("getXrayState", "release") + stopCalls, events)
        assertFalse(running)
    }

    @Test
    fun lastRecoveryAttemptCanSucceedWhileKeepaliveSettingWaitsForTheLock() = runTest {
        val protections = mutableListOf<Boolean?>()
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), protect = { protections += it })
        manager.start()
        assertSettled(manager, active)
        running = false
        startedAddresses.clear()
        reply = { if (it == "runXray" && startedAddresses.size < 3) nativeError else null }
        val ready = CompletableDeferred<Unit>()
        coEvery { proxy.awaitReady(any()) } coAnswers { ready.await() }
        testScheduler.advanceTimeBy(45_000L)
        testScheduler.runCurrent()
        assertEquals(3, startedAddresses.size)
        assertEquals(XrayHealth.RECOVERING, manager.state.value.health)
        manager.setEnhancedKeepalive(true)
        ready.complete(Unit)
        assertSettled(manager, active.copy(enhancedKeepalive = true))
        assertEquals(true, protections.last())
        assertFalse(null in protections)
        assertTrue(running)
    }

    @Test
    fun retryWaitingForOperationFollowsNewestNetworkExactlyOnce() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network)
        manager.start()
        assertSettled(manager, active)
        running = false
        reply = { if (it == "runXray") nativeError else null }
        testScheduler.advanceTimeBy(45_000L)
        testScheduler.runCurrent()
        assertEquals(XrayHealth.FAILED, manager.state.value.health)
        reply = { null }
        events.clear()
        val completeBatch = CompletableDeferred<Unit>()
        batch = { flow { completeBatch.await(); emit(Batch(0, intArrayOf(23))) } }
        manager.testAll()
        testScheduler.runCurrent()
        assertTrue(manager.state.value.testingAll)
        manager.retry()
        testScheduler.runCurrent()
        network.value = network.value.copy(networkGeneration = 3L)
        manager.retry()
        testScheduler.runCurrent()
        assertTrue(events.isEmpty())
        completeBatch.complete(Unit)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(5_000L)
        assertEquals(XrayHealth.NORMAL, manager.state.value.health)
        assertEquals(1, events.count { it == "runXray" })
        assertEquals(1, events.count { it == "publish" })
        assertEquals(legacyId, manager.state.value.selectedId)
    }

    @Test
    fun manualHttpSuccessDoesNotReplaceScheduledHttpsCheckAndLateResultsAreDiscarded() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network)
        manager.start()
        testScheduler.runCurrent()
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(119_000L)
        manager.testLatency()
        assertSettled(manager, active.copy(routeChecks = true, latencyMs = 27L))
        testScheduler.advanceTimeBy(31_000L)
        testScheduler.runCurrent()
        assertEquals(listOf(XrayProbe.LATENCY, XrayProbe.ROUTE), probeTargets)
        val done = CompletableDeferred<Long>()
        probe = { done.await() }
        manager.testLatency()
        testScheduler.runCurrent()
        network.value = network.value.copy(isOnline = false)
        done.complete(42L)
        assertSettled(manager, active.copy(routeChecks = true, health = XrayHealth.OFFLINE))
        assertEquals(listOf(XrayProbe.LATENCY, XrayProbe.ROUTE, XrayProbe.LATENCY), probeTargets)
    }

    @Test
    fun offlineRouteIsRecheckedAfterNetworkRecoveryWithoutRestartingCore() = runTest {
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network)
        manager.start()
        assertSettled(manager, active)
        events.clear()
        network.value = network.value.copy(isOnline = false)
        testScheduler.runCurrent()
        assertSettled(manager, active.copy(health = XrayHealth.OFFLINE))

        network.value = network.value.copy(isOnline = true)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue(manager.state.value.health == XrayHealth.OFFLINE || manager.state.value.health == XrayHealth.CHECKING)
        advanceUntil(5_000) { manager.state.value.health == XrayHealth.NORMAL }

        assertTrue(manager.state.value.running)
        assertEquals(0, events.count { it == "runXray" })
        assertTrue("release" !in events)
    }

    @Test
    fun configuredBackupIsNotProbedOrSelectedWhenRouteChecksAreDisabled() = runTest {
        var backupChecks = 0
        val manager = manager(
            network = MutableStateFlow(NetworkStatus.Snapshot()),
            probeBackup = { backupChecks++; true }
        )
        manager.start()
        assertSettled(manager, active)
        manager.add(betaLink)
        testScheduler.runCurrent()
        val betaId = manager.state.value.nodes.last().id
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(betaId)
        testScheduler.runCurrent()
        manager.setRouteChecks(false)
        testScheduler.runCurrent()
        assertFalse(manager.state.value.routeChecks)
        probe = { throw IOException(detail) }
        events.clear()

        testScheduler.advanceTimeBy(3 * 60_000L)
        testScheduler.runCurrent()

        assertEquals(0, events.count { it == "measure" })
        assertEquals(0, backupChecks)
        assertEquals(legacyId, manager.state.value.selectedId)
        assertEquals(betaId, manager.state.value.backupId)
        assertTrue(manager.state.value.running)
        assertEquals(1, startedAddresses.size)
    }

    @Test
    fun manualStopAndTaskRemovalNeverTriggerAutomaticRecovery() = runTest {
        val stopped = manager(network = MutableStateFlow(NetworkStatus.Snapshot()))
        stopped.start()
        assertSettled(stopped, active)
        stopped.stop()
        assertSettled(stopped, saved)
        events.clear()
        testScheduler.advanceTimeBy(24 * 60 * 60 * 1_000L)
        testScheduler.runCurrent()
        assertFalse(stopped.state.value.running)
        assertTrue(events.none { it == "runXray" || it == "measure" })

        val removed = manager(network = MutableStateFlow(NetworkStatus.Snapshot()))
        removed.start()
        assertSettled(removed, active)
        removed.setSuspended(true)
        assertSettled(removed, saved)
        events.clear()
        testScheduler.advanceTimeBy(24 * 60 * 60 * 1_000L)
        testScheduler.runCurrent()
        assertFalse(removed.state.value.running)
        assertTrue(events.none { it == "runXray" || it == "measure" })
    }

    @Test
    fun backupSwitchRequiresRouteChecksAndThreeFailedPrimaryMeasurements() = runTest {
        var backupChecks = 0
        var expectedBackupId: String? = null
        val manager = manager(
            network = MutableStateFlow(NetworkStatus.Snapshot()),
            probeBackup = { id ->
                assertEquals(expectedBackupId, id)
                backupChecks++
                true
            }
        )
        manager.start()
        assertSettled(manager, active)
        manager.add(betaLink)
        testScheduler.runCurrent()
        val betaId = manager.state.value.nodes.last().id
        expectedBackupId = betaId
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(betaId)
        testScheduler.runCurrent()
        assertEquals(betaId, manager.state.value.backupId)
        manager.testLatency()
        testScheduler.runCurrent()
        assertEquals(27L, manager.state.value.latencyMs)
        probe = { throw IOException(detail) }
        events.clear()

        advanceUntil(10 * 60_000L) {
            manager.state.value.selectedId == betaId && manager.state.value.backupId == null &&
                manager.state.value.health == XrayHealth.NORMAL
        }

        assertTrue(events.count { it == "measure" } >= 3)
        assertTrue(backupChecks > 0)
        assertEquals(betaId, manager.state.value.selectedId)
        assertEquals(null, manager.state.value.backupId)
        assertEquals(null, manager.state.value.latencyMs)
        assertTrue(manager.state.value.running)
        assertEquals("beta.example.test", startedAddresses.last())
    }

    @Test
    fun manualSuccessBetweenFailedRouteChecksNeitherResetsFailuresNorSelectsBackup() = runTest {
        var backupChecks = 0
        val manager = manager(
            network = MutableStateFlow(NetworkStatus.Snapshot()),
            probeBackup = { backupChecks++; true }
        )
        manager.start()
        testScheduler.runCurrent()
        manager.add(betaLink)
        testScheduler.runCurrent()
        val backup = manager.state.value.nodes.last().id
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(backup)
        testScheduler.runCurrent()
        probe = { throw IOException(detail) }
        advanceUntil(150_000L) { probeTargets.size == 2 }
        assertEquals(listOf(XrayProbe.ROUTE, XrayProbe.ROUTE), probeTargets)
        probe = { 17L }
        manager.testLatency()
        testScheduler.runCurrent()
        assertEquals(17L, manager.state.value.latencyMs)
        assertEquals(XrayHealth.DEGRADED, manager.state.value.health)
        assertEquals(legacyId, manager.state.value.selectedId)
        assertEquals(0, backupChecks)
        probe = { throw IOException(detail) }
        advanceUntil(20_000L) { manager.state.value.selectedId == backup }
        assertEquals(listOf(XrayProbe.ROUTE, XrayProbe.ROUTE, XrayProbe.LATENCY, XrayProbe.ROUTE), probeTargets)
        assertEquals(1, backupChecks)
    }

    @Test
    fun networkChangeDuringBackupSaveKeepsOriginalCiphertextAndReopensPrimaryOnly() = runTest {
        captureHealthLogs()
        val network = MutableStateFlow(NetworkStatus.Snapshot())
        val manager = manager(network = network, probeBackup = { true })
        val beta = startWithBackup(manager)
        val original = file.readBytes()
        events.clear()
        duringWrite = { network.value = network.value.copy(networkGeneration = 2L) }
        probe = { throw IOException(detail) }
        testScheduler.advanceTimeBy(150_000L)
        testScheduler.runCurrent()
        assertEquals(2L, network.value.networkGeneration)
        assertEquals(listOf("node.example.test", "beta.example.test", "node.example.test"), startedAddresses)
        assertEquals(1, events.count { it == "publish" })
        assertFalse("release" in events)
        assertTrue(original.contentEquals(file.readBytes()))
        assertEquals(legacyId, manager.state.value.selectedId)
        assertEquals(beta, manager.state.value.backupId)
        assertEquals(XrayHealth.NORMAL, manager.state.value.health)
        assertEquals(null, manager.state.value.error)
        assertTrue(healthLogs.last().contains("route=FAILED backup=OK switch=STALE"))
    }

    @Test
    fun stoppingWhileBackupStartsDoesNotPublishOrRestartThePreviousNode() = runTest {
        val manager = manager(network = MutableStateFlow(NetworkStatus.Snapshot()), probeBackup = { true })
        manager.add(betaLink)
        testScheduler.runCurrent()
        val beta = manager.state.value.nodes.last().id
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(beta)
        testScheduler.runCurrent()
        manager.start()
        testScheduler.runCurrent()
        probe = { throw IOException(detail) }
        val ready = CompletableDeferred<Unit>()
        coEvery { proxy.awaitReady(any()) } coAnswers { if (startedAddresses.size > 1) ready.await() }
        events.clear()
        advanceUntil(180_000L) { startedAddresses.size == 2 }
        assertEquals(XrayHealth.RECOVERING, manager.state.value.health)
        manager.stop()
        ready.complete(Unit)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(600_000L)
        assertEquals(listOf("node.example.test", "beta.example.test"), startedAddresses)
        assertEquals(legacyId, store.read().selectedId)
        assertEquals(1, events.count { it == "release" })
        assertTrue("publish" !in events)
        assertFalse(manager.state.value.running)
        assertFalse(running)
    }

    @Test
    fun failedBackupProbeKeepsPrimaryAndReportsDegradedHealth() = runTest {
        var backupChecks = 0
        var betaId: String? = null
        val manager = manager(
            network = MutableStateFlow(NetworkStatus.Snapshot()),
            probeBackup = { id ->
                assertEquals(betaId, id)
                backupChecks++
                false
            }
        )
        manager.start()
        assertSettled(manager, active)
        manager.add(betaLink)
        testScheduler.runCurrent()
        betaId = manager.state.value.nodes.last().id
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(betaId)
        testScheduler.runCurrent()
        probe = { throw IOException(detail) }
        events.clear()

        advanceUntil(10 * 60_000L) { backupChecks > 0 && manager.state.value.health == XrayHealth.DEGRADED }

        assertTrue(events.count { it == "measure" } >= 3)
        assertEquals(legacyId, manager.state.value.selectedId)
        assertEquals(betaId, manager.state.value.backupId)
        assertEquals(XrayHealth.DEGRADED, manager.state.value.health)
        assertTrue(manager.state.value.running)
        assertEquals(1, startedAddresses.size)
        assertTrue(startedAddresses.all { it == "node.example.test" })
    }

    @Test
    fun stoppingDuringBackupProbeCancelsItWithoutSwitchingRoutes() = runTest {
        val backupStarted = CompletableDeferred<Unit>()
        var backupCancelled = false
        val manager = manager(
            network = MutableStateFlow(NetworkStatus.Snapshot()),
            probeBackup = {
                backupStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    backupCancelled = true
                }
            }
        )
        manager.start()
        assertSettled(manager, active)
        manager.add(betaLink)
        testScheduler.runCurrent()
        val betaId = manager.state.value.nodes.last().id
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setBackup(betaId)
        testScheduler.runCurrent()
        probe = { throw IOException(detail) }

        advanceUntil(10 * 60_000L) { backupStarted.isCompleted }
        manager.stop()
        testScheduler.runCurrent()

        assertTrue(backupCancelled)
        assertFalse(manager.state.value.running)
        assertEquals(legacyId, manager.state.value.selectedId)
        assertEquals(betaId, manager.state.value.backupId)
        assertTrue(startedAddresses.all { it == "node.example.test" })
        assertTrue(events.count { it == "measure" } >= 3)
    }

    @Test
    fun routeCheckAndCpuKeepaliveOptionsAreAppliedAndReleased() = runTest {
        val protections = mutableListOf<Boolean?>()
        val manager = manager(protect = { protections += it })
        manager.start()
        assertSettled(manager, active)
        assertFalse(manager.state.value.routeChecks)
        assertFalse(manager.state.value.enhancedKeepalive)
        assertFalse(manager.state.value.restoreOnOpen)
        assertEquals(null, manager.state.value.backupId)
        manager.setRouteChecks(true)
        testScheduler.runCurrent()
        manager.setEnhancedKeepalive(true)
        testScheduler.runCurrent()
        assertTrue(manager.state.value.routeChecks)
        assertTrue(manager.state.value.enhancedKeepalive)
        assertTrue(true in protections)

        manager.setEnhancedKeepalive(false)
        testScheduler.runCurrent()
        assertFalse(manager.state.value.enhancedKeepalive)
        assertTrue(false in protections)
        manager.stop()
        assertSettled(manager, saved.copy(routeChecks = true))
        assertEquals(null, protections.last())
    }
}
