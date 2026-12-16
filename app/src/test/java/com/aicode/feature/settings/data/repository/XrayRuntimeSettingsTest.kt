package com.aicode.feature.settings.data.repository

import android.app.Application
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
class XrayRuntimeSettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val settings get() = XrayRuntimeSettings(context)

    @Before
    fun enter() = TaskKeepaliveController.onAppVisible(context)

    @After
    fun leave() {
        TaskKeepaliveController.onTaskRemoved(context)
        TaskKeepaliveController.onAppVisible(context)
    }

    @Test
    fun optInIsIndependentOfRunningAndManualStopDisarmsOnlyThisLaunch() {
        val original = settings
        assertFalse(original.enhancedKeepalive)
        assertFalse(original.routeChecks)
        assertFalse(original.restoreOnOpen)
        assertTrue(original.remember(running = true))
        assertFalse(settings.pending)
        assertTrue(original.remember(running = false, restore = true))
        assertTrue(settings.restoreOnOpen)
        assertFalse(settings.pending)
        original.setChecks(true)
        original.setEnhanced(true)
        assertTrue(original.remember(running = true))
        assertTrue(settings.pending)
        assertTrue(settings.enhancedKeepalive)
        assertTrue(settings.routeChecks)
        assertTrue(original.remember(running = false))
        assertFalse(settings.pending)
        assertTrue(settings.restoreOnOpen)
        original.remember(running = true)
        assertTrue(settings.pending)
        original.remember(running = true, restore = false)
        assertFalse(settings.pending)
        assertFalse(settings.restoreOnOpen)
    }

    @Test
    @Config(sdk = [29])
    fun pendingRestoreIsNotTreatedAsAUserStopBeforeApi30() {
        assertTrue(settings.remember(running = true, restore = true))
        assertTrue(settings.pending)
        assertFalse(settings.userStopped())
        assertTrue(settings.pending)
    }

    @Test
    fun enablingRestoreWhileSuspendedWaitsForANewStartAfterAppIsVisible() {
        val live = settings
        assertFalse(live.restoreOnOpen)
        TaskKeepaliveController.onTaskRemoved(context)
        assertTrue(TaskKeepaliveController.states.value.suspended)
        assertTrue(live.remember(running = true, restore = true))
        assertTrue(settings.restoreOnOpen)
        assertFalse(settings.pending)

        TaskKeepaliveController.onAppVisible(context)
        assertFalse(settings.pending)
        assertTrue(live.remember(running = true))
        assertTrue(settings.pending)
    }

    @Test
    fun userRemovalClearsPendingEvenBeforeManagerReceivesSuspension() {
        val live = settings
        assertTrue(live.remember(running = true, restore = true))
        assertTrue(settings.pending)
        TaskKeepaliveController.onTaskRemoved(context)
        assertFalse(settings.pending)
        assertTrue(live.remember(running = true))
        assertFalse(settings.pending)
        TaskKeepaliveController.onAppVisible(context)
        assertTrue(settings.restoreOnOpen)
        assertFalse(settings.pending)
    }
}
