package com.aicode.feature.devicedebug

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.devicedebug.data.DeviceUiBridge
import com.aicode.feature.devicedebug.domain.DeviceSessionManager
import com.aicode.feature.devicedebug.presentation.DeviceDebugSettings
import com.aicode.feature.devicedebug.presentation.DeviceDebugViewModel
import com.aicode.feature.settings.presentation.component.AppPermissionsSection
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w400dp-h1000dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class DeviceDebugSettingsTest {
    @Test
    fun refreshReadsTheActualBridgeConnectionWithoutTreatingABoundPackageAsConnected() {
        val manager = mockk<DeviceSessionManager>()
        val bridge = mockk<DeviceUiBridge>()
        val target = MutableStateFlow<String?>("com.example.deviceagent.test")
        var connected = false
        every { manager.activePackage } returns target
        every { bridge.connected } answers { connected }
        val viewModel = DeviceDebugViewModel(manager, bridge)

        assertFalse(viewModel.connected.value)
        connected = true
        assertFalse(viewModel.connected.value)
        viewModel.refresh()
        assertTrue(viewModel.connected.value)
        connected = false
        viewModel.refresh()
        assertFalse(viewModel.connected.value)
        assertEquals(target.value, viewModel.activePackage.value)
        verify(exactly = 0) { manager.stopAll() }
    }

    @Test
    fun activePackageChangesAreExposedWithoutAnExtraRefresh() {
        val manager = mockk<DeviceSessionManager>()
        val bridge = mockk<DeviceUiBridge>()
        val target = MutableStateFlow<String?>(null)
        every { manager.activePackage } returns target
        every { bridge.connected } returns true
        val viewModel = DeviceDebugViewModel(manager, bridge)

        assertSame(target, viewModel.activePackage)
        assertNull(viewModel.activePackage.value)
        target.value = "com.example.deviceagent.test"
        assertEquals(target.value, viewModel.activePackage.value)
        target.value = null
        assertNull(viewModel.activePackage.value)
        verify(exactly = 1) { bridge.connected }
    }

    @Test
    fun stopRevokesBothBoundAndPendingTestsWithoutDisablingTheService() {
        val manager = mockk<DeviceSessionManager>()
        val bridge = mockk<DeviceUiBridge>()
        val target = MutableStateFlow<String?>("com.example.deviceagent.test")
        every { manager.activePackage } returns target
        every { bridge.connected } returns true
        every { manager.stopAll() } answers { target.value = null }
        val viewModel = DeviceDebugViewModel(manager, bridge)

        viewModel.stopAll()
        assertNull(viewModel.activePackage.value)
        assertTrue(viewModel.connected.value)
        viewModel.stopAll()
        verify(exactly = 2) { manager.stopAll() }
        assertNull(viewModel.activePackage.value)
    }

    @Test(timeout = 30_000)
    fun connectionAndAuthorizationStayDistinctAndStopDoesNotOpenAConfirmation(): Unit = render {
        assertTrue(hasText(R.string.device_debug_disconnected))
        assertTrue(hasText(R.string.device_debug_target_none))
        connected = true
        pump(12)
        assertTrue(hasText(R.string.device_debug_connected))
        assertTrue(hasText(R.string.device_debug_target_none))
        packageName = "com.example.deviceagent.test"
        pump(12)
        assertTrue(texts().contains(packageName))
        assertFalse(hasText(R.string.device_debug_target_none))
        connected = false
        pump(12)
        assertTrue(hasText(R.string.device_debug_disconnected))
        assertTrue(texts().contains(packageName))

        clickStop()

        assertEquals(1, stops)
        assertNull(packageName)
        assertTrue(hasText(R.string.device_debug_target_none))
        assertNull(ShadowDialog.getLatestDialog())
        clickStop()
        assertEquals(2, stops)
        assertTrue(nodes().none { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch })
    }

    @Test(timeout = 30_000)
    fun permissionsKeepTheOriginalSwitchAndRefreshTheBridgeWhenResumed(): Unit = render(permissions = true) {
        assertTrue(refreshes > 0)
        assertEquals(3, nodes().count { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch })
        assertTrue(textNode(R.string.device_debug_title).positionInRoot.y >
            textNode(R.string.settings_accessibility_service).positionInRoot.y)
        assertTrue(textNode(R.string.mobile_build_title).positionInRoot.y >
            textNode(R.string.device_debug_title).positionInRoot.y)
        val before = refreshes

        resume()
        pump(12)

        assertEquals(before + 1, refreshes)
        assertTrue(hasText(R.string.device_debug_target_none))
    }

    private class Ui(
        val activity: ComponentActivity,
        private val view: ComposeView,
        private val permissions: Boolean,
        val pump: (Int) -> Unit,
        val resume: () -> Unit
    ) {
        var connected by mutableStateOf(false)
        var packageName by mutableStateOf<String?>(null)
        var stops = 0
        var refreshes = 0

        @Composable
        fun Content() {
            val stop = {
                stops++
                packageName = null
            }
            if (permissions) {
                AppPermissionsSection(
                    shizukuState = ShizukuState.READY,
                    onRequestShizukuPermission = {},
                    onOpenShizuku = {},
                    onRefreshShizuku = {},
                    connectedDeviceService = connected,
                    activeDevicePackage = packageName,
                    onRefreshDeviceService = { refreshes++ },
                    onStopDeviceTest = stop
                )
            } else {
                DeviceDebugSettings(connected = connected, packageName = packageName, onStop = stop)
            }
        }

        fun nodes(): List<SemanticsNode> = findRoot(view)?.semanticsOwner
            ?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()

        fun texts(): List<String> = nodes().flatMap {
            it.config.getOrNull(SemanticsProperties.Text)?.map { text -> text.text }.orEmpty()
        }

        fun hasText(resource: Int): Boolean = activity.getString(resource) in texts()

        fun textNode(resource: Int): SemanticsNode = nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == activity.getString(resource) } == true
        }

        fun clickStop() {
            val action = generateSequence(textNode(R.string.device_debug_stop)) { it.parent }
                .firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick)?.action }
            assertTrue(action())
            pump(12)
        }
    }

    private fun render(permissions: Boolean = false, inspect: Ui.() -> Unit): Unit = runTest(timeout = 20.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        var frame = 0L
        fun layout() {
            view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            findRoot(view)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view, permissions, { count -> repeat(count) {
            repeat(4) { shadowOf(Looper.getMainLooper()).runOneTask() }
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            layout()
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
        } }, { controller.pause().resume() })
        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    AIEditorTheme(darkTheme = false) { ui.Content() }
                }
            }
            activity.setContentView(view)
            for (attempt in 0 until 120) {
                if (ui.hasText(R.string.device_debug_title)) break
                ui.pump(1)
            }
            if (!ui.hasText(R.string.device_debug_title)) fail("Device debug settings did not compose")
            ui.pump(24)
            ui.inspect()
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
        }
    }

    companion object {
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
    }
}
