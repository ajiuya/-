package com.aicode.feature.devicedebug.data

import android.accessibilityservice.AccessibilityService
import android.app.Application
import android.app.KeyguardManager
import android.graphics.ColorSpace
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceTarget
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.shadows.ShadowHardwareBuffer
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE,
    shadows = [DeviceUiBridgeTest.CountedNodeShadow::class, DeviceUiBridgeTest.CountedWindowShadow::class,
        DeviceUiBridgeTest.CountedBufferShadow::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeviceUiBridgeTest {
    private val dispatcher = StandardTestDispatcher()
    private val target = DeviceTarget("com.example.target", 10_001, 1, setOf("signer"))
    private lateinit var bridge: DeviceUiBridge
    private lateinit var service: AccessibilityService
    private lateinit var root: AccessibilityNodeInfo
    private lateinit var window: AccessibilityWindowInfo
    private lateinit var visibleWindows: List<AccessibilityWindowInfo>
    private lateinit var keyguard: KeyguardManager

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        CountedNodeShadow.textReads.clear()
        CountedNodeShadow.descriptionReads.clear()
        CountedWindowShadow.rootReads.clear()
        bridge = DeviceUiBridge()
        service = mockk(relaxed = true)
        keyguard = mockk(relaxed = true)
        val power = mockk<PowerManager> { every { isInteractive } returns true }
        val display = mockk<Display> { every { rotation } returns 0 }
        val manager = mockk<WindowManager> { every { defaultDisplay } returns display }
        every { service.getSystemService(KeyguardManager::class.java) } returns keyguard
        every { service.getSystemService(PowerManager::class.java) } returns power
        every { service.getSystemService(WindowManager::class.java) } returns manager
        every { service.mainExecutor } returns Executor { it.run() }
        window = window()
        root = node()
        shadowOf(window).setRoot(root)
        visibleWindows = listOf(window)
        every { service.windows } answers { visibleWindows.map { AccessibilityWindowInfo.obtain(it) } }
        bridge.attach(service)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun enablingAndReceivingEventsNeverStartsCollectionWithoutActivation() = runTest(dispatcher) {
        assertFalse(DeviceUiBridge().connected)
        assertTrue(bridge.connected)
        bridge.invalidate(service)
        failure("DEVICE_SESSION_INACTIVE") { bridge.observe(target) {} }
        failure("DEVICE_SESSION_INACTIVE") { bridge.capture(target) {} }
        failure("DEVICE_SESSION_INACTIVE") { bridge.perform(target, "old", "node", "click", null) {} }
        verify(exactly = 0) { service.windows }
        verify(exactly = 0) { service.rootInActiveWindow }
        assertEquals(0, CountedWindowShadow.rootReads[7] ?: 0)
    }

    @Test fun activationGenerationChangesAndOnlyTheExactTargetIsAccepted() = runTest(dispatcher) {
        val before = bridge.generation
        bridge.activate(target)
        assertTrue(bridge.generation > before)
        failure("DEVICE_TARGET_MISMATCH") { bridge.observe(target.copy(uid = 10_002)) {} }
        failure("DEVICE_TARGET_MISMATCH") { bridge.observe(target.copy(versionCode = 2)) {} }
        failure("DEVICE_TARGET_MISMATCH") { bridge.observe(target.copy(signers = setOf("other"))) {} }
        verify(exactly = 0) { service.windows }
        val first = bridge.observe(target) {}
        val second = bridge.observe(target) {}
        assertNotEquals(first.id, second.id)
        assertNotEquals(first.nodes.single().id, second.nodes.single().id)
        assertEquals(bridge.generation, second.generation)
        assertFalse(second.truncated)
        assertEquals(2, CountedWindowShadow.rootReads[7])
    }

    @Test fun clearDisconnectAndInterruptRevokeActivationAndOldObservations() = runTest(dispatcher) {
        bridge.activate(target)
        val first = bridge.observe(target) {}
        val generation = bridge.generation
        bridge.clear()
        assertTrue(bridge.generation > generation)
        assertTrue(bridge.connected)
        failure("DEVICE_SESSION_INACTIVE") { bridge.observe(target) {} }
        bridge.activate(target)
        failure("OBSERVATION_STALE") { bridge.perform(target, first.id, first.nodes.single().id, "click", null) {} }
        val activeGeneration = bridge.generation
        bridge.interrupt(service)
        assertTrue(bridge.generation > activeGeneration)
        failure("DEVICE_SESSION_INACTIVE") { bridge.observe(target) {} }
        bridge.activate(target)
        val interruptedGeneration = bridge.generation
        bridge.detach(service)
        assertFalse(bridge.connected)
        assertTrue(bridge.generation > interruptedGeneration)
        bridge.attach(service)
        failure("DEVICE_SESSION_INACTIVE") { bridge.observe(target) {} }
    }

    @Test fun lateCallbacksFromAReplacedServiceCannotRevokeTheNewConnection() = runTest(dispatcher) {
        val replacement = mockk<AccessibilityService>(relaxed = true)
        bridge.attach(replacement)
        bridge.activate(target)
        val generation = bridge.generation
        bridge.invalidate(service)
        bridge.interrupt(service)
        bridge.detach(service)
        assertEquals(generation, bridge.generation)
        assertTrue(bridge.connected)
        bridge.clear()
    }

    @Test fun eventsAndExpiredObservationsPreventActionsBeforeDispatch() = runTest(dispatcher) {
        bridge.activate(target)
        val first = bridge.observe(target) {}
        bridge.invalidate(service)
        failure("OBSERVATION_STALE") { bridge.perform(target, first.id, first.nodes.single().id, "click", null) {} }
        val fresh = bridge.observe(target) {}
        ShadowSystemClock.advanceBy(Duration.ofMillis(10_001))
        failure("OBSERVATION_STALE") { bridge.perform(target, fresh.id, fresh.nodes.single().id, "click", null) {} }
        assertTrue(shadowOf(root).performedActions.isEmpty())
    }

    @Test fun changedFingerprintWindowAndPathAreNotActedOn() = runTest(dispatcher) {
        bridge.activate(target)
        val first = bridge.observe(target) {}
        root.text = "Different action"
        failure("NODE_CHANGED") { bridge.perform(target, first.id, first.nodes.single().id, "click", null) {} }
        root.text = "Accept"
        shadowOf(window).setLayer(4)
        failure("WINDOW_CHANGED") { bridge.perform(target, first.id, first.nodes.single().id, "click", null) {} }
        shadowOf(window).setLayer(0)
        val child = node()
        root.className = "android.widget.FrameLayout"
        shadowOf(root).addChild(child)
        root.text = "Screen"
        val nested = bridge.observe(target) {}
        val childId = nested.nodes.single { it.path == listOf(0) }.id
        ReflectionHelpers.setField(shadowOf(root), "children", emptyList<AccessibilityNodeInfo>())
        failure("NODE_CHANGED") { bridge.perform(target, nested.id, childId, "click", null) {} }
        assertTrue(shadowOf(root).performedActions.isEmpty())
        assertTrue(shadowOf(child).performedActions.isEmpty())
    }

    @Test fun targetLeavingAfterTheCallIsReportedAsDispatchedNotRetryable() = runTest(dispatcher) {
        bridge.activate(target)
        val first = bridge.observe(target) {}
        shadowOf(root).setOnPerformActionListener { _, _ ->
            root.packageName = "com.example.other"
            true
        }
        val outcome = bridge.perform(target, first.id, first.nodes.single().id, "click", null) {}
        assertTrue(outcome.dispatched)
        assertEquals(true, outcome.accepted)
        assertFalse(outcome.targetVisible)
        assertNull(outcome.observation)
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), shadowOf(root).performedActions)
        failure("OBSERVATION_STALE") { bridge.perform(target, first.id, first.nodes.single().id, "click", null) {} }
    }

    @Test fun aMatchingNodeIsDispatchedOnceAndReturnsANewObservation() = runTest(dispatcher) {
        bridge.activate(target)
        val first = bridge.observe(target) {}
        val outcome = bridge.perform(target, first.id, first.nodes.single().id, "click", null) {}
        assertTrue(outcome.dispatched)
        assertEquals(true, outcome.accepted)
        assertTrue(outcome.targetVisible)
        assertNotNull(outcome.observation)
        assertNotEquals(first.id, outcome.observation!!.id)
        failure("OBSERVATION_STALE") { bridge.perform(target, first.id, first.nodes.single().id, "click", null) {} }
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), shadowOf(root).performedActions)
    }

    @Test fun rejectedNodeActionIsStillDispatchedAndVisibleWithoutBeingRetried() = runTest(dispatcher) {
        bridge.activate(target)
        shadowOf(root).setOnPerformActionListener { _, _ -> false }
        val first = bridge.observe(target) {}
        val outcome = bridge.perform(target, first.id, first.nodes.single().id, "click", null) {}
        assertTrue(outcome.dispatched)
        assertEquals(false, outcome.accepted)
        assertTrue(outcome.targetVisible)
        assertNotNull(outcome.observation)
        assertNotEquals(first.id, outcome.observation!!.id)
        failure("OBSERVATION_STALE") { bridge.perform(target, first.id, first.nodes.single().id, "click", null) {} }
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), shadowOf(root).performedActions)
        verify(exactly = 0) { service.performGlobalAction(any()) }
    }

    @Test fun rejectedBackActionIsStillDispatchedAndVisibleWithoutBeingRetried() = runTest(dispatcher) {
        bridge.activate(target)
        every { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) } returns false
        val first = bridge.observe(target) {}
        val outcome = bridge.perform(target, first.id, null, "back", null) {}
        assertTrue(outcome.dispatched)
        assertEquals(false, outcome.accepted)
        assertTrue(outcome.targetVisible)
        assertNotNull(outcome.observation)
        failure("OBSERVATION_STALE") { bridge.perform(target, first.id, null, "back", null) {} }
        verify(exactly = 1) { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
        assertTrue(shadowOf(root).performedActions.isEmpty())
    }

    @Test fun exceptionsFromEitherDispatchApiKeepAcceptanceUnknownAndNeverRetry() = runTest(dispatcher) {
        bridge.activate(target)
        shadowOf(root).setOnPerformActionListener { _, _ -> throw IllegalStateException("dispatch interrupted") }
        every { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) } throws IllegalStateException("dispatch interrupted")
        for (action in listOf("click", "back")) {
            val first = bridge.observe(target) {}
            val nodeId = if (action == "back") null else first.nodes.single().id
            val outcome = bridge.perform(target, first.id, nodeId, action, null) {}
            assertTrue(outcome.dispatched)
            assertNull(outcome.accepted)
            assertFalse(outcome.targetVisible)
            assertNull(outcome.observation)
            failure("OBSERVATION_STALE") { bridge.perform(target, first.id, nodeId, action, null) {} }
        }
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), shadowOf(root).performedActions)
        verify(exactly = 1) { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
    }

    @Test fun scrollingAndTextUseNodeActionsAndOnlyBackUsesAGlobalAction() = runTest(dispatcher) {
        bridge.activate(target)
        root.isScrollable = true
        root.isEditable = true
        root.inputType = InputType.TYPE_CLASS_TEXT
        root.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        root.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        root.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        root.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
        for (action in listOf("scrollForward", "scrollBackward", "setText")) {
            val observed = bridge.observe(target) {}
            val result = bridge.perform(target, observed.id, observed.nodes.single().id, action, if (action == "setText") "test" else null) {}
            assertTrue(result.dispatched)
            assertEquals(true, result.accepted)
        }
        val performed = shadowOf(root).performedActionsWithArgs
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
            AccessibilityNodeInfo.ACTION_SET_TEXT), performed.map { it.first })
        assertNull(performed[0].second)
        assertNull(performed[1].second)
        assertEquals("test", performed[2].second.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE))
        every { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) } returns true
        val observed = bridge.observe(target) {}
        val back = bridge.perform(target, observed.id, null, "back", null) {}
        assertTrue(back.dispatched)
        assertEquals(true, back.accepted)
        verify(exactly = 1) { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
        verify(exactly = 0) { service.dispatchGesture(any(), any(), any()) }
    }

    @Test fun revocationFromTheDispatchedActionReturnsAnOutcomeWithoutPublishingANewTree() = runTest(dispatcher) {
        bridge.activate(target)
        val first = bridge.observe(target) {}
        shadowOf(root).setOnPerformActionListener { _, _ ->
            bridge.clear()
            true
        }
        val outcome = bridge.perform(target, first.id, first.nodes.single().id, "click", null) {}
        assertTrue(outcome.dispatched)
        assertEquals(true, outcome.accepted)
        assertFalse(outcome.targetVisible)
        assertNull(outcome.observation)
    }

    @Test fun passwordInAnyChildRejectsTheWholePageBeforeReadingItsText() = runTest(dispatcher) {
        bridge.activate(target)
        root.className = "android.widget.FrameLayout"
        val password = node().apply { isPassword = true }
        shadowOf(root).addChild(password)
        failure("SENSITIVE_UI") { bridge.observe(target) {} }
        failure("SENSITIVE_UI") { bridge.capture(target) {} }
        assertTrue((CountedNodeShadow.textReads[root.uniqueId] ?: 0) > 0)
        assertTrue((CountedNodeShadow.descriptionReads[root.uniqueId] ?: 0) > 0)
        assertEquals(0, CountedNodeShadow.textReads[password.uniqueId] ?: 0)
        assertEquals(0, CountedNodeShadow.descriptionReads[password.uniqueId] ?: 0)
        verify(exactly = 0) { service.takeScreenshotOfWindow(any(), any(), any()) }
    }

    @Test fun lockedOrObscuredWindowsDoNotExposeRootContent() = runTest(dispatcher) {
        bridge.activate(target)
        every { keyguard.isKeyguardLocked } returns true
        failure("SCREEN_LOCKED") { bridge.observe(target) {} }
        verify(exactly = 0) { service.windows }
        every { keyguard.isKeyguardLocked } returns false
        val overlay = window(id = 8, type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            bounds = Rect(10, 10, 100, 100), focused = false)
        visibleWindows = listOf(window, overlay)
        failure("WINDOW_OBSCURED") { bridge.observe(target) {} }
        assertEquals(0, CountedWindowShadow.rootReads[7] ?: 0)
        assertEquals(0, CountedWindowShadow.rootReads[8] ?: 0)
        shadowOf(overlay).setType(AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        failure("INPUT_METHOD_VISIBLE") { bridge.observe(target) {} }
        assertEquals(0, CountedWindowShadow.rootReads[7] ?: 0)
        assertEquals(0, CountedWindowShadow.rootReads[8] ?: 0)
    }

    @Test fun webviewsAndUninspectablePagesCannotBeObservedOrCaptured() = runTest(dispatcher) {
        bridge.activate(target)
        root.className = "android.webkit.WebView"
        failure("WEBVIEW_UNSUPPORTED") { bridge.observe(target) {} }
        failure("WEBVIEW_UNSUPPORTED") { bridge.capture(target) {} }
        root.className = "com.example.CanvasView"
        failure("CUSTOM_UI_UNSUPPORTED") { bridge.observe(target) {} }
        verify(exactly = 0) { service.takeScreenshotOfWindow(any(), any(), any()) }
    }

    @Test fun checksRunOutsideBridgeMonitorAndRevocationAfterReadingCannotPublish() = runTest(dispatcher) {
        bridge.activate(target)
        val monitor = DeviceUiBridge::class.java.getDeclaredField("monitor").apply { isAccessible = true }.get(bridge)
        var checks = 0
        failure("DEVICE_SESSION_INVALIDATED") {
            bridge.observe(target) {
                assertFalse(Thread.holdsLock(monitor))
                assertTrue(bridge.connected)
                assertTrue(bridge.generation > 0)
                checks++
                if (checks == 3) bridge.clear()
            }
        }
        assertEquals(3, checks)
    }

    @Test fun screenshotUsesOnlyTheWindowApiAndAStaleCallbackCannotPublish() = runTest(dispatcher) {
        bridge.activate(target)
        var callback: AccessibilityService.TakeScreenshotCallback? = null
        every { service.takeScreenshotOfWindow(7, any(), any()) } answers { callback = thirdArg() }
        val result = async {
            runCatching { bridge.capture(target) {} }.exceptionOrNull()
        }
        runCurrent()
        assertNotNull(callback)
        bridge.clear()
        val buffer = HardwareBuffer.create(1, 1, HardwareBuffer.RGBA_8888, 1, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
        try {
            val screenshot = ReflectionHelpers.callConstructor(AccessibilityService.ScreenshotResult::class.java,
                ClassParameter.from(HardwareBuffer::class.java, buffer),
                ClassParameter.from(ColorSpace::class.java, ColorSpace.get(ColorSpace.Named.SRGB)),
                ClassParameter.from(Long::class.javaPrimitiveType!!, SystemClock.elapsedRealtime()))
            callback!!.onSuccess(screenshot)
            runCurrent()
            assertEquals("DEVICE_SESSION_INVALIDATED", (result.await() as DeviceFailure).code)
            assertTrue(buffer.isClosed)
            assertEquals(1, Shadow.extract<CountedBufferShadow>(buffer).closeCalls)
        } finally {
            if (!buffer.isClosed) buffer.close()
        }
        verify(exactly = 1) { service.takeScreenshotOfWindow(7, any(), any()) }
        verify(exactly = 0) { service.takeScreenshot(any(), any(), any()) }
    }

    @Test
    @Config(sdk = [33])
    fun olderAndroidHasNoFullscreenScreenshotFallback() = runTest(dispatcher) {
        bridge.activate(target)
        failure("SCREENSHOT_SCOPE_UNSUPPORTED") { bridge.capture(target) {} }
        verify(exactly = 0) { service.windows }
        verify(exactly = 0) { service.takeScreenshot(any(), any(), any()) }
    }

    private fun node(): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
        packageName = target.packageName
        className = "android.widget.Button"
        text = "Accept"
        contentDescription = null
        viewIdResourceName = "com.example.target:id/accept"
        uniqueId = UUID.randomUUID().toString()
        isClickable = true
        isEnabled = true
        isVisibleToUser = true
        addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        setBoundsInScreen(Rect(10, 10, 200, 80))
        shadowOf(this).setRefreshReturnValue(true)
        shadowOf(this).setAccessibilityWindowInfo(this@DeviceUiBridgeTest.window)
    }

    private fun window(
        id: Int = 7,
        type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
        bounds: Rect = Rect(0, 0, 500, 800),
        focused: Boolean = true,
    ): AccessibilityWindowInfo = AccessibilityWindowInfo.obtain().also {
        shadowOf(it).apply {
            setId(id)
            setType(type)
            setActive(focused)
            setFocused(focused)
            setLayer(0)
            setDisplayId(0)
            setPictureInPicture(false)
            setBoundsInScreen(bounds)
        }
    }

    @Implements(AccessibilityNodeInfo::class)
    class CountedNodeShadow : ShadowAccessibilityNodeInfo() {
        @RealObject lateinit var realNode: AccessibilityNodeInfo

        @Implementation override fun getText(): CharSequence? {
            val id = realNode.uniqueId ?: error("Missing node identity")
            textReads[id] = (textReads[id] ?: 0) + 1
            return super.getText()
        }

        @Implementation fun getContentDescription(): CharSequence? {
            val id = realNode.uniqueId ?: error("Missing node identity")
            descriptionReads[id] = (descriptionReads[id] ?: 0) + 1
            return Shadow.directlyOn(realNode, AccessibilityNodeInfo::class.java, "getContentDescription")
        }

        companion object {
            val textReads = mutableMapOf<String, Int>()
            val descriptionReads = mutableMapOf<String, Int>()
        }
    }

    @Implements(AccessibilityWindowInfo::class)
    class CountedWindowShadow : ShadowAccessibilityWindowInfo() {
        @RealObject lateinit var realWindow: AccessibilityWindowInfo

        @Implementation override fun getRoot(): AccessibilityNodeInfo? {
            val id = realWindow.id
            rootReads[id] = (rootReads[id] ?: 0) + 1
            return super.getRoot()
        }

        companion object {
            val rootReads = mutableMapOf<Int, Int>()
        }
    }

    @Implements(HardwareBuffer::class)
    class CountedBufferShadow : ShadowHardwareBuffer() {
        @RealObject lateinit var realBuffer: HardwareBuffer
        var closeCalls = 0
            private set

        @Implementation fun close() {
            closeCalls++
            Shadow.directlyOn<Any?, HardwareBuffer>(realBuffer, HardwareBuffer::class.java, "close")
        }
    }

    private suspend fun failure(code: String, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $code")
        } catch (failure: DeviceFailure) {
            assertEquals(code, failure.code)
        }
    }
}
