package com.aicode.feature.plugin.overlay

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.data.PluginOverlayPositionRepository
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.InstalledPlugin
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginCapabilityGrant
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginError
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginManifest
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.domain.PluginOverlayDefinition
import com.aicode.feature.plugin.domain.PluginOverlayRef
import com.aicode.feature.plugin.domain.PluginOverlaySurface
import com.aicode.feature.plugin.domain.PluginOverlaySurfaceRef
import com.aicode.feature.plugin.domain.PluginRuntime
import com.aicode.feature.plugin.domain.PluginRuntimeRef
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.plugin.domain.PluginStatus
import com.aicode.feature.plugin.domain.SemVer
import com.aicode.feature.plugin.runtime.PluginActions
import com.aicode.feature.plugin.runtime.PluginFileWatchApi
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.plugin.runtime.PluginHostException
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.plugin.runtime.PluginRuntimeManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.util.ArrayDeque
import javax.inject.Provider
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class PluginOverlayManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fixtures = mutableListOf<Fixture>()
    private lateinit var dispatcher: TestDispatcher
    private val empty = JsonObject(emptyMap())
    private val target = buildJsonObject { put("overlayId", ID) }

    @Before fun setup() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        ShadowSettings.setCanDrawOverlays(true)
        mockkStatic(WebViewFeature::class, WebViewCompat::class)
        every { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) } returns true
        every { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } returns true
        every { WebViewCompat.addWebMessageListener(any(), any(), any(), any()) } returns Unit
        every { WebViewCompat.removeWebMessageListener(any(), any()) } returns Unit
        every { WebViewCompat.addDocumentStartJavaScript(any(), any(), any()) } returns mockk<ScriptHandler>(relaxed = true)
    }

    @After fun cleanup() {
        fixtures.forEach { it.manager.closeAll() }
        dispatcher.scheduler.runCurrent()
        fixtures.forEach { fixture ->
            val field = PluginOverlayManager::class.java.getDeclaredField("scope").apply { isAccessible = true }
            (field.get(fixture.manager) as CoroutineScope).cancel()
            fixture.backgrounds.forEach { it.close() }
        }
        dispatcher.scheduler.runCurrent()
        unmockkStatic(WebViewFeature::class, WebViewCompat::class)
        Dispatchers.resetMain()
    }

    @Test fun revocationIsImmediateWhileCreateHoldsGateAndCleanupWaitsForIt() = runTest {
        val f = fixture()
        val pause = f.pausePosition()
        val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
        pause.first.await()
        val revoke = async { f.manager.revokePermissionAndClosePlugin(PLUGIN) }
        runCurrent()
        assertTrue(f.grants.value.isEmpty())
        assertFalse(revoke.isCompleted)
        assertFalse(f.manager.hasOverlays())
        pause.second.complete(Unit)
        assertEquals("CAPABILITY_REQUIRED", (create.await().exceptionOrNull() as PluginHostException).code)
        assertEquals(PluginOperationResult.Success, revoke.await())
        assertTrue(f.added.isEmpty())
        f.assertBackgroundsClosed()
    }

    @Test fun fastRegrantCannotAuthorizeAnInFlightCreateUsingThePreviousToken() = runTest {
        val f = fixture()
        val pause = f.pausePosition()
        val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
        pause.first.await()
        f.grants.value = emptyMap()
        f.grant("replacement-token")
        pause.second.complete(Unit)
        assertEquals("CAPABILITY_REQUIRED", (create.await().exceptionOrNull() as PluginHostException).code)
        assertTrue(f.capabilities.checkGranted(f.capture, PluginCapability.OVERLAY))
        runCurrent()
        assertFalse(f.manager.hasOverlays())
        assertTrue(f.added.isEmpty())
        f.assertBackgroundsClosed()
    }

    @Test fun fastRegrantClosesOldEntryAndOnlyAnExplicitCreateCanOpenANewInstance() = runTest {
        val f = fixture()
        f.manager.create(f.invocation(), empty)
        val old = f.added.single()
        val oldClose = PluginOverlayWindow::class.java.getDeclaredField("onClose").apply { isAccessible = true }.get(old) as Function0<*>
        val pause = f.pausePosition()
        val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
        pause.first.await()
        f.grants.value = emptyMap()
        f.grant("replacement-token")
        pause.second.complete(Unit)
        assertTrue(create.await().isFailure)
        runCurrent()
        assertFalse(f.manager.hasOverlays())
        assertEquals(listOf(old), f.removed)
        assertTrue(shadowOf(old.session.webView).wasDestroyCalled())
        assertEquals(1, f.added.size)
        coEvery { f.positions.get(any(), any()) } returns null
        f.manager.create(f.invocation(), empty)
        val replacement = f.added.last()
        assertNotSame(old, replacement)
        withContext(Dispatchers.Main.immediate) { oldClose.invoke() }
        assertTrue(f.manager.hasOverlays())
        assertEquals(listOf(old), f.removed)
        assertFalse(shadowOf(replacement.session.webView).wasDestroyCalled())
        verify(exactly = 0) { f.plugins.capture(any()) }
    }

    @Test fun disableDuringSuspendedCreateCannotAttach() = runTest {
        val f = fixture()
        val pause = f.pausePosition()
        val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
        pause.first.await()
        f.active = false
        f.publish()
        pause.second.complete(Unit)
        assertTrue(create.await().exceptionOrNull() is PluginCaptureException)
        runCurrent()
        assertFalse(f.manager.hasOverlays())
        assertTrue(f.added.isEmpty())
        f.assertBackgroundsClosed()
    }

    @Test fun changedContentDuringSuspendedCreateCannotAttach() = runTest {
        val f = fixture()
        val pause = f.pausePosition()
        val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
        pause.first.await()
        File(f.root, "page.html").appendText("changed")
        pause.second.complete(Unit)
        assertEquals(PluginErrorCode.CONTENT_CHANGED, (create.await().exceptionOrNull() as PluginCaptureException).error.code)
        assertFalse(f.manager.hasOverlays())
        assertTrue(f.added.isEmpty())
        f.assertBackgroundsClosed()
    }

    @Test fun systemPermissionIsRecheckedAfterSuspendedPositionLookup() = runTest {
        val f = fixture()
        val pause = f.pausePosition()
        val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
        pause.first.await()
        ShadowSettings.setCanDrawOverlays(false)
        pause.second.complete(Unit)
        assertEquals("OVERLAY_SYSTEM_PERMISSION_MISSING", (create.await().exceptionOrNull() as PluginHostException).code)
        assertTrue(f.added.isEmpty())
        f.assertBackgroundsClosed()
    }

    @Test fun closeAllAndServiceStopInvalidateInFlightCreateEvenWhenPermissionIsStillGranted() = runTest {
        for (serviceStop in listOf(false, true)) {
            val f = fixture()
            val pause = f.pausePosition()
            val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
            pause.first.await()
            if (serviceStop) f.manager.onServiceStopped() else f.manager.closeAll()
            pause.second.complete(Unit)
            assertTrue(create.await().exceptionOrNull() is CancellationException)
            runCurrent()
            assertTrue(f.capabilities.checkGranted(f.capture, PluginCapability.OVERLAY))
            assertFalse(f.manager.hasOverlays())
            assertTrue(f.added.isEmpty())
            f.assertBackgroundsClosed()
        }
    }

    @Test fun capturedContextIsReleasedAndCancellationIsNotConvertedToServiceFailure() = runTest {
        val f = fixture()
        val cancelled = CancellationException("Background source revoked")
        f.backgroundCheck = { throw cancelled }
        val failure = runCatching { f.manager.create(f.invocation(), empty) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(cancelled.message, failure?.message)
        f.backgroundCheck = {}
        assertTrue(f.backgrounds.isNotEmpty())
        f.assertBackgroundsClosed()
        assertTrue(f.added.isEmpty())
    }

    @Test fun synchronousSecureBridgeFailureDoesNotDeadlockAndReleasesEveryResourceOnce() = runTest {
        val f = fixture()
        every { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) } returns false
        mockkStatic(Dispatchers::class)
        val failure = try {
            every { Dispatchers.IO } returns dispatcher
            runCatching { withTimeout(5_000) { f.manager.create(f.invocation(), empty) } }.exceptionOrNull()
        } finally { unmockkStatic(Dispatchers::class) }
        assertTrue("Expected secure bridge rejection, got $failure", failure is PluginHostException)
        assertEquals("PAGE_UNSUPPORTED", (failure as PluginHostException).code)
        verify(exactly = 1) { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) }
        assertFalse(f.manager.hasOverlays())
        assertEquals(f.added, f.removed)
        assertTrue(shadowOf(f.added.single().session.webView).wasDestroyCalled())
        verify(exactly = 1) { f.watches.closePage(any()) }
        f.assertBackgroundsClosed()
    }

    @Test fun attachFailurePreservesTheFailureAndReleasesSubscriptionsAndCapturedContext() = runTest {
        for (failure in listOf(IllegalStateException("Window attachment failed"), CancellationException("Attachment cancelled"))) {
            val f = fixture()
            every { f.windowManager.addView(any(), any()) } throws failure
            val actual = runCatching { f.manager.create(f.invocation(), empty) }.exceptionOrNull()
            assertEquals(failure.javaClass, actual?.javaClass)
            assertEquals(failure.message, actual?.message)
            assertFalse(f.manager.hasOverlays())
            verify(exactly = 1) { f.watches.closePage(any()) }
            f.assertBackgroundsClosed()
        }
    }

    @Test fun cancellingRevocationWhileItWaitsForGateStillClosesTheExistingWindow() = runTest {
        val f = fixture()
        f.manager.create(f.invocation(), empty)
        val pause = f.pausePosition()
        val create = async { runCatching { f.manager.create(f.invocation(), empty) } }
        pause.first.await()
        val revoke = async { f.manager.revokePermissionAndClosePlugin(PLUGIN) }
        runCurrent()
        assertTrue(f.grants.value.isEmpty())
        revoke.cancel()
        runCurrent()
        assertFalse(revoke.isCompleted)
        pause.second.complete(Unit)
        assertTrue(create.await().isFailure)
        revoke.join()
        assertTrue(revoke.isCancelled)
        assertFalse(f.manager.hasOverlays())
        assertEquals(f.added, f.removed)
        f.assertBackgroundsClosed()
    }

    @Test fun updatePostMessageAndCloseWaitBehindAnInFlightCreate() = runTest {
        val f = fixture()
        val pause = f.pausePosition()
        val invocation = f.invocation()
        val create = async { f.manager.create(invocation, empty) }
        pause.first.await()
        val update = async { f.manager.update(invocation, buildJsonObject { put("overlayId", ID); put("width", 160) }) }
        val post = async { f.manager.postMessage(invocation, target) }
        val close = async { f.manager.close(invocation, target) }
        runCurrent()
        assertFalse(update.isCompleted)
        assertFalse(post.isCompleted)
        assertFalse(close.isCompleted)
        pause.second.complete(Unit)
        create.await()
        assertEquals(JsonPrimitive(160f), update.await()["width"])
        assertEquals(JsonPrimitive(true), post.await()["ok"])
        assertEquals(JsonPrimitive(true), close.await()["ok"])
        assertFalse(f.manager.hasOverlays())
        f.assertBackgroundsClosed()
    }

    @Test fun revokeFailureAndCancellationStillWaitForCleanupWithoutSystemPermission() = runTest {
        for (cancelled in listOf(false, true)) {
            val f = fixture()
            f.manager.create(f.invocation(), empty)
            val expected = PluginOperationResult.Failure(listOf(PluginError(PluginErrorCode.STORAGE_FAILED)))
            coEvery { f.capabilities.revoke(PLUGIN, PluginCapability.OVERLAY) } coAnswers {
                f.grants.value = emptyMap()
                if (cancelled) throw CancellationException("Revocation persistence cancelled")
                expected
            }
            ShadowSettings.setCanDrawOverlays(false)
            val result = runCatching { f.manager.revokePermissionAndClosePlugin(PLUGIN) }
            if (cancelled) assertTrue(result.exceptionOrNull() is CancellationException) else assertEquals(expected, result.getOrThrow())
            assertFalse(f.manager.hasOverlays())
            assertEquals(f.added, f.removed)
            f.assertBackgroundsClosed()
            ShadowSettings.setCanDrawOverlays(true)
        }
    }

    @Test fun reuseUpdatePostMessageAndCloseOperateOnTheSameLiveWindow() = runTest {
        val f = fixture()
        val invocation = f.invocation()
        val first = f.manager.create(invocation, empty)
        assertEquals(first, f.manager.create(invocation, empty))
        assertEquals(1, f.added.size)
        assertTrue(runCatching { f.backgrounds.last().checkCurrent() }.exceptionOrNull() is CancellationException)
        val updated = f.manager.update(invocation, buildJsonObject {
            put("overlayId", ID); put("width", 160); put("height", 180); put("visibilityPolicy", "background"); put("visible", false)
        })
        assertEquals(JsonPrimitive(160f), updated["width"])
        assertEquals(JsonPrimitive(180f), updated["height"])
        assertEquals(JsonPrimitive("background"), updated["visibilityPolicy"])
        assertEquals(JsonPrimitive(true), f.manager.postMessage(invocation, target)["ok"])
        ShadowSettings.setCanDrawOverlays(false)
        assertEquals("OVERLAY_SYSTEM_PERMISSION_MISSING", (runCatching { f.manager.update(invocation, target) }.exceptionOrNull() as PluginHostException).code)
        assertEquals("OVERLAY_SYSTEM_PERMISSION_MISSING", (runCatching { f.manager.create(invocation, empty) }.exceptionOrNull() as PluginHostException).code)
        assertEquals(JsonPrimitive(true), f.manager.close(invocation, target)["ok"])
        assertFalse(f.manager.hasOverlays())
        f.assertBackgroundsClosed()
        coVerify { f.gateway.captureBackgroundContext(f.capture, PluginCapability.OVERLAY, "original-token") }
    }

    @Test fun ownedUpdateRejectsAStaleGrantBeforeChangingTheWindow() = runTest {
        val f = fixture()
        val invocation = f.invocation()
        f.manager.create(invocation, empty)
        runCurrent()
        val gateField = PluginOverlayManager::class.java.getDeclaredField("gate").apply { isAccessible = true }
        val gate = gateField.get(f.manager) as Mutex
        gate.lock()
        val update = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { f.manager.update(invocation, buildJsonObject { put("overlayId", ID); put("width", 300) }) }
        }
        try {
            assertFalse(update.isCompleted)
            f.grants.value = emptyMap()
            f.grant("replacement-token")
            runCurrent()
            assertTrue(f.manager.hasOverlays())
            assertTrue(f.removed.isEmpty())
        } finally { gate.unlock() }
        val failure = update.await().exceptionOrNull()
        assertEquals("CAPABILITY_REQUIRED", (failure as PluginHostException).code)
        assertEquals(JsonPrimitive(96f), f.added.single().describe()["width"])
        assertFalse(f.manager.hasOverlays())
        verify(exactly = 0) { f.windowManager.updateViewLayout(any(), any()) }
        f.assertBackgroundsClosed()
    }

    @Test fun queuedPageMessageStopsAfterDisableBeforeStaleWindowCleanupWithoutEscaping() = runTest {
        val f = fixture(withRuntime = true)
        f.manager.create(f.invocation(), empty)
        runCurrent()
        val window = f.added.single()
        val bridgeField = window.session.javaClass.getDeclaredField("bridge").apply { isAccessible = true }
        val bridge = bridgeField.get(window.session)
        val callField = bridge.javaClass.getDeclaredField("call").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val pageCall = callField.get(bridge) as (suspend (String, JsonObject) -> JsonElement)
        val pendingIo = ArrayDeque<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { pendingIo.addLast(block) }
        }
        mockkStatic(Dispatchers::class)
        try {
            every { Dispatchers.IO } returns io
            val message = async(Dispatchers.Main.immediate) { pageCall("overlay.postMessage", buildJsonObject { put("payload", "queued") }) }
            runCurrent()
            assertEquals(1, pendingIo.size)
            pendingIo.removeFirst().run()
            runCurrent()
            assertTrue(message.isCompleted)
            assertEquals(JsonNull, message.await())
            assertEquals(1, pendingIo.size)
            assertTrue(f.capture.content.runtime != null)
            val checksBeforeMessage = f.activeChecks
            f.active = false
            f.publish()
            assertTrue(f.manager.hasOverlays())
            assertFalse(shadowOf(window.session.webView).wasDestroyCalled())
            val uncaught = mutableListOf<Throwable>()
            val thread = Thread.currentThread()
            val previousHandler = thread.uncaughtExceptionHandler
            try {
                thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> uncaught += failure }
                pendingIo.removeFirst().run()
            } finally { thread.uncaughtExceptionHandler = previousHandler }
            assertTrue(f.activeChecks > checksBeforeMessage)
            assertTrue(uncaught.isEmpty())
            assertTrue(pendingIo.isEmpty())
            assertTrue(f.manager.hasOverlays())
            runCurrent()
            assertFalse(f.manager.hasOverlays())
            assertEquals(listOf(window), f.removed)
            assertTrue(shadowOf(window.session.webView).wasDestroyCalled())
            f.assertBackgroundsClosed()
        } finally { unmockkStatic(Dispatchers::class) }
        verify(exactly = 0) { f.runtimeProvider.get() }
        coVerify(exactly = 0) { f.runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 1) { f.watches.closePage(any()) }
    }

    @Test fun bareOverlayCloseIgnoresManagedTargetWhileHostCloseUsesIt() = runTest {
        val f = fixture()
        f.routeGatewayManagement()
        f.manager.create(f.invocation(), empty)
        val window = f.added.single()
        val call = f.pageCall(window)
        val missing = buildJsonObject { put("overlayId", "$PLUGIN:missing") }
        val failure = runCatching { call("host.overlay.close", missing) }.exceptionOrNull()
        assertEquals("OVERLAY_NOT_FOUND", (failure as PluginHostException).code)
        assertTrue(f.manager.hasOverlays())
        assertEquals(JsonPrimitive(ID), call("overlay.self", empty).let { it as JsonObject }["overlayId"])
        assertEquals(JsonNull, call("overlay.close", missing))
        assertFalse(f.manager.hasOverlays())
        assertEquals(listOf(window), f.removed)
        coVerify(exactly = 1) { f.gateway.call(any(), "host.overlay.close", missing) }
        coVerify(exactly = 0) { f.gateway.call(any(), "overlay.close", any()) }
        f.assertBackgroundsClosed()
    }

    @Test fun barePostMessageGoesToRuntimeWhileHostPostMessageGoesToTheManagedPage() = runTest {
        val f = fixture(withRuntime = true)
        f.routeGatewayManagement()
        val entered = CompletableDeferred<Unit>()
        var callback: (suspend (String, JsonObject) -> JsonElement)? = null
        var runtimeArgs: JsonObject? = null
        coEvery { f.runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            assertEquals("overlay.message", thirdArg<String>())
            runtimeArgs = arg(3)
            callback = arg(5)
            entered.complete(Unit)
            JsonNull
        }
        f.manager.create(f.invocation(), empty)
        val window = f.added.single()
        val call = f.pageCall(window)
        val payload = buildJsonObject { put("value", "to-runtime") }
        assertEquals(JsonNull, call("overlay.postMessage", buildJsonObject { put("overlayId", "ignored-target"); put("payload", payload) }))
        withContext(Dispatchers.Default) { withTimeout(5000) { entered.await() } }
        assertEquals(buildJsonObject { put("overlayId", ID); put("payload", payload) }, runtimeArgs)
        val hostPayload = buildJsonObject { put("overlayId", ID); put("payload", "to-page") }
        assertEquals(JsonPrimitive(true), (call("host.overlay.postMessage", hostPayload) as JsonObject)["ok"])
        assertTrue(shadowOf(window.session.webView).lastEvaluatedJavascript.contains("to-page"))
        assertEquals("METHOD_NOT_SUPPORTED", (runCatching { requireNotNull(callback)("host.plugin.invoke", empty) }.exceptionOrNull() as PluginHostException).code)
        coVerify(exactly = 1) { f.gateway.call(any(), "host.overlay.postMessage", hostPayload) }
        coVerify(exactly = 0) { f.gateway.call(any(), "overlay.postMessage", any()) }
        coVerify(exactly = 1) { f.runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun overlayPageKeepsLocalSubscriptionsAndOwnRuntimeInvocationOutsideProcessApis() = runTest {
        val f = fixture(withRuntime = true, watches = spyk(PluginFileWatchApi(mockk(), mockk(), mockk())))
        f.routeGatewayManagement()
        val pageOpen = slot<() -> Boolean>()
        coEvery { f.watches.watch(any(), any(), any(), capture(pageOpen)) } coAnswers {
            assertTrue(pageOpen.captured())
            buildJsonObject { put("subscriptionId", "watch-one") }
        }
        val processForbidden = listOf("host.plugin.invoke", "host.ui.close", "host.ui.overlay", "host.fs.watch", "host.fs.unwatch")
        val processCalls = mutableListOf<String>()
        coEvery { f.runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            assertEquals("configuration.read", thirdArg<String>())
            val callback = arg<suspend (String, JsonObject) -> JsonElement>(5)
            for (method in processForbidden) {
                assertEquals(method, "METHOD_NOT_SUPPORTED", (runCatching { callback(method, empty) }.exceptionOrNull() as PluginHostException).code)
                processCalls += method
            }
            JsonPrimitive("saved")
        }
        f.manager.create(f.invocation(), empty)
        val call = f.pageCall(f.added.single())
        assertEquals(JsonPrimitive("watch-one"), (call("fs.watch", buildJsonObject {
            put("subscriptionId", "watch-one"); put("path", "data://")
        }) as JsonObject)["subscriptionId"])
        assertEquals(JsonPrimitive(true), (call("fs.unwatch", buildJsonObject { put("subscriptionId", "watch-one") }) as JsonObject)["ok"])
        val args = buildJsonObject { put("handler", "configuration.read"); put("args", empty) }
        assertEquals(JsonPrimitive("saved"), call("plugin.invoke", args))
        assertEquals(processForbidden, processCalls)
        for (method in processForbidden) {
            assertEquals(method, "METHOD_NOT_SUPPORTED", (runCatching { call(method, args) }.exceptionOrNull() as PluginHostException).code)
        }
        assertEquals("METHOD_NOT_SUPPORTED", (runCatching { call("ui.overlay", empty) }.exceptionOrNull() as PluginHostException).code)
        assertEquals(JsonNull, call("ui.close", empty))
        assertFalse(f.manager.hasOverlays())
        assertFalse(pageOpen.captured())
        coVerify(exactly = 1) { f.watches.watch(any(), any(), any(), any()) }
        coVerify(exactly = 1) { f.watches.unwatchRequest(any(), any(), match { it["subscriptionId"] == JsonPrimitive("watch-one") }) }
        coVerify(exactly = 1) { f.watches.unwatch(any(), any(), "watch-one") }
        coVerify(exactly = 1) { f.runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { f.gateway.call(any(), "fs.watch", any()) }
        coVerify(exactly = 0) { f.gateway.call(any(), "plugin.invoke", any()) }
        f.assertBackgroundsClosed()
    }

    @Test fun queuedOldPageMutationsCannotChangeAReplacementWithTheSameId() = runTest {
        for (method in listOf("overlay.resize", "host.overlay.update")) {
            val f = fixture()
            f.routeGatewayManagement()
            val control = f.invocation()
            f.manager.create(control, empty)
            runCurrent()
            val old = f.added.single()
            val call = f.pageCall(old)
            val gateField = PluginOverlayManager::class.java.getDeclaredField("gate").apply { isAccessible = true }
            val gate = gateField.get(f.manager) as Mutex
            mockkStatic(Dispatchers::class)
            try {
                every { Dispatchers.IO } returns dispatcher
                gate.lock()
                val close = async(start = CoroutineStart.UNDISPATCHED) { f.manager.close(control, target) }
                val replacement = async(start = CoroutineStart.UNDISPATCHED) { f.manager.create(control, empty) }
                val stale = async { runCatching { call(method, buildJsonObject { put("overlayId", ID); put("width", 300); put("height", 300) }) } }
                runCurrent()
                assertFalse(stale.isCompleted)
                gate.unlock()
                close.await()
                replacement.await()
                assertTrue(stale.await().exceptionOrNull() is CancellationException)
                val current = f.added.last()
                assertNotSame(old, current)
                assertEquals(JsonPrimitive(96f), current.describe()["width"])
                assertEquals(listOf(old), f.removed)
                assertFalse(shadowOf(current.session.webView).wasDestroyCalled())
                verify(exactly = 0) { f.windowManager.updateViewLayout(any(), any()) }
            } finally {
                if (gate.isLocked) gate.unlock()
                unmockkStatic(Dispatchers::class)
            }
        }
    }

    @Test fun stoppedServiceRejectsQueuedPageMessageBeforeTheWindowCanBeDetached() = runTest {
        val f = fixture(withRuntime = true)
        f.manager.create(f.invocation(), empty)
        runCurrent()
        val window = f.added.single()
        val call = f.pageCall(window)
        val pendingIo = ArrayDeque<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { pendingIo.addLast(block) }
        }
        mockkStatic(Dispatchers::class)
        try {
            every { Dispatchers.IO } returns io
            val message = async(Dispatchers.Main.immediate) { call("overlay.postMessage", empty) }
            runCurrent()
            pendingIo.removeFirst().run()
            runCurrent()
            assertEquals(JsonNull, message.await())
            assertEquals(1, pendingIo.size)
        } finally { unmockkStatic(Dispatchers::class) }
        val gate = PluginOverlayManager::class.java.getDeclaredField("gate").apply { isAccessible = true }.get(f.manager) as Mutex
        gate.lock()
        try {
            f.manager.onServiceStopped()
            runCurrent()
            assertFalse(window.isDisposed)
            pendingIo.removeFirst().run()
            runCurrent()
            verify(exactly = 0) { f.runtimeProvider.get() }
            coVerify(exactly = 0) { f.runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        } finally { gate.unlock() }
        runCurrent()
        assertTrue(window.isDisposed)
        f.assertBackgroundsClosed()
    }

    @Test fun queuedOldRuntimeMessageCannotRunAfterSameGrantWindowReplacement() = runTest {
        val f = fixture(withRuntime = true)
        val control = f.invocation()
        f.manager.create(control, empty)
        runCurrent()
        val old = f.added.single()
        val call = f.pageCall(old)
        val pendingIo = ArrayDeque<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { pendingIo.addLast(block) }
        }
        mockkStatic(Dispatchers::class)
        try {
            every { Dispatchers.IO } returns io
            val message = async(Dispatchers.Main.immediate) { call("overlay.postMessage", buildJsonObject { put("payload", "old-window") }) }
            runCurrent()
            assertEquals(1, pendingIo.size)
            pendingIo.removeFirst().run()
            runCurrent()
            assertEquals(JsonNull, message.await())
            assertEquals(1, pendingIo.size)
        } finally { unmockkStatic(Dispatchers::class) }
        f.manager.close(control, target)
        f.manager.create(control, empty)
        val current = f.added.last()
        assertNotSame(old, current)
        pendingIo.removeFirst().run()
        runCurrent()
        assertTrue(pendingIo.isEmpty())
        assertTrue(f.manager.hasOverlays())
        assertEquals(listOf(old), f.removed)
        assertFalse(shadowOf(current.session.webView).wasDestroyCalled())
        verify(exactly = 0) { f.runtimeProvider.get() }
        coVerify(exactly = 0) { f.runtime.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    private fun fixture(withRuntime: Boolean = false, watches: PluginFileWatchApi = mockk(relaxed = true)): Fixture =
        Fixture(withRuntime, watches).also { fixtures += it }

    private inner class Fixture(withRuntime: Boolean, val watches: PluginFileWatchApi) {
        val root = temporary.newFolder()
        private val data = temporary.newFolder()
        val plugins = mockk<PluginManager>()
        val capabilities = mockk<PluginCapabilityRepository>()
        val positions = mockk<PluginOverlayPositionRepository>(relaxed = true)
        val gateway = mockk<PluginHostGateway>()
        val runtime = mockk<PluginRuntimeManager>()
        val runtimeProvider = mockk<Provider<PluginRuntimeManager>>()
        val actions = PluginActions(gateway, runtime)
        private val sourceIdentity = Any()
        private val runtimeOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, "overlay-fixture:$PLUGIN")
        val windowManager = mockk<WindowManager>(relaxed = true)
        val added = mutableListOf<PluginOverlayWindow>()
        val removed = mutableListOf<PluginOverlayWindow>()
        val backgrounds = mutableListOf<PluginInvocationContext>()
        val grants = MutableStateFlow<Map<String, PluginCapabilityGrant>>(emptyMap())
        val snapshots = MutableStateFlow(PluginSnapshot())
        var active = true
        var activeChecks = 0
        var backgroundCheck: () -> Unit = {}
        val capture: PluginCapture
        val manager: PluginOverlayManager

        init {
            File(root, "page.html").writeText("<html>Overlay fixture</html>")
            if (withRuntime) File(root, "main.js").writeText("export function message() {}")
            val hashes = PluginFiles.hashTree(root)
            val hash = PluginFiles.contentHash(hashes)
            val record = PluginRecord(PLUGIN, "1.0.0", true, 1, archiveSha256 = hash, manifestSha256 = hash,
                installRevision = "revision-one", contentHash = hash, fileHashes = hashes, trustHash = hash)
            val manifest = PluginManifest(1, PLUGIN, LocalizedText.single("Overlay"), SemVer(1, 0, 0), "test", "", LocalizedText.single(""), "MIT", "1.0.0",
                overlay = PluginOverlayRef("Show a test surface", listOf(PluginOverlaySurfaceRef("ball", "page.html", 96, 96))),
                runtime = if (withRuntime) PluginRuntimeRef("javascript", "main.js") else null)
            val surface = PluginOverlaySurface(PLUGIN, "ball", "page.html", root, "1.0.0", 96, 96, true)
            val process = if (withRuntime) PluginRuntime(PLUGIN, "javascript", root, File(root, "main.js"), listOf("node", "main.js")) else null
            capture = PluginCapture(record, manifest, PluginContent(runtime = process, overlay = PluginOverlayDefinition(PLUGIN, "Show a test surface", listOf(surface))), root,
                { current ->
                    current.checkActive()
                    if (PluginFiles.hashTree(root) != hashes) throw PluginCaptureException(PluginError(PluginErrorCode.CONTENT_CHANGED))
                }, { activeChecks++; if (!active) throw PluginCaptureException(PluginError(PluginErrorCode.STALE_CAPTURE)) })
            publish()
            every { plugins.snapshot } returns snapshots
            every { capabilities.grants } returns grants
            coEvery { capabilities.ensureLoaded() } returns Unit
            every { capabilities.checkGranted(any(), PluginCapability.OVERLAY) } answers {
                active && grants.value["$PLUGIN:${PluginCapability.OVERLAY.name}"]?.let {
                    it.installRevision == capture.installRevision && it.contentHash == capture.contentHash && it.activationEpoch == capture.activationEpoch
                } == true
            }
            coEvery { capabilities.revoke(PLUGIN, PluginCapability.OVERLAY) } coAnswers {
                grants.value = emptyMap()
                PluginOperationResult.Success
            }
            grant("original-token")
            coEvery { positions.get(any(), any()) } returns null
            coEvery { gateway.requireCapability(any(), PluginCapability.OVERLAY) } returns Unit
            coEvery { gateway.captureBackgroundContext(any(), PluginCapability.OVERLAY, any()) } answers {
                invocation(background = true).also { backgrounds += it }
            }
            every { runtimeProvider.get() } returns runtime
            every { watches.events } returns MutableSharedFlow()
            val foreground = mockk<AppForegroundMonitor>()
            every { foreground.isForeground } returns MutableStateFlow(false)
            every { foreground.current() } returns false
            every { windowManager.addView(any(), any()) } answers {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                added += firstArg<PluginOverlayWindow>()
            }
            every { windowManager.removeViewImmediate(any()) } answers {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                removed += firstArg<PluginOverlayWindow>()
            }
            every { windowManager.updateViewLayout(any(), any()) } answers {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val context = object : ContextWrapper(app) {
                override fun getSystemService(name: String): Any? = if (name == Context.WINDOW_SERVICE) windowManager else super.getSystemService(name)
            }
            manager = PluginOverlayManager(context, plugins, capabilities, positions, foreground, Provider { gateway }, Provider { actions }, runtimeProvider, watches)
        }

        fun invocation(background: Boolean = false) = PluginInvocationContext(capture, null, "", null, data, MutableSharedFlow(),
            sourceIdentity = sourceIdentity, background = background, runtimeOwner = runtimeOwner) {
            if (background) backgroundCheck()
        }
        fun pageCall(window: PluginOverlayWindow): suspend (String, JsonObject) -> JsonElement {
            val bridgeField = window.session.javaClass.getDeclaredField("bridge").apply { isAccessible = true }
            val bridge = bridgeField.get(window.session)
            val callField = bridge.javaClass.getDeclaredField("call").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            return callField.get(bridge) as (suspend (String, JsonObject) -> JsonElement)
        }
        fun routeGatewayManagement() {
            coEvery { gateway.call(any(), any(), any()) } coAnswers {
                val invocation = firstArg<PluginInvocationContext>()
                val method = PluginHostGateway.canonicalMethod(secondArg())
                val params = thirdArg<JsonObject>()
                invocation.whileCurrent {
                    when (method) {
                        "overlay.close" -> manager.close(invocation, params)
                        "overlay.update" -> manager.update(invocation, params)
                        "overlay.postMessage" -> manager.postMessage(invocation, params)
                        else -> throw PluginHostException("METHOD_NOT_SUPPORTED", "Unsupported test host method")
                    }
                }
            }
        }
        fun publish() {
            snapshots.value = PluginSnapshot(snapshots.value.revision + 1,
                listOf(InstalledPlugin(capture.record, if (active) PluginStatus.ENABLED else PluginStatus.DISABLED, capture.manifest, capture.content)))
        }
        fun grant(token: String) {
            val grant = PluginCapabilityGrant(token, PLUGIN, capture.installRevision, capture.contentHash, capture.activationEpoch,
                PluginCapability.OVERLAY, "Show a test surface", capture.record.source, 1)
            grants.value = mapOf(grant.key to grant)
        }
        fun pausePosition(): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { positions.get(any(), any()) } coAnswers { entered.complete(Unit); release.await(); null }
            return entered to release
        }
        fun assertBackgroundsClosed() {
            backgrounds.forEach { assertTrue(runCatching { it.checkCurrent() }.exceptionOrNull() is CancellationException) }
        }
    }

    private companion object {
        const val PLUGIN = "sample.plugin"
        const val ID = "$PLUGIN:ball"
    }
}
