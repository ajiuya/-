package com.aicode.feature.plugin.presentation

import android.app.Application
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.isDebugInspectorInfoEnabled
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.domain.workflow.WorkflowDescriptor
import com.aicode.feature.agent.presentation.ChatSearchState
import com.aicode.feature.agent.presentation.FileBrowseState
import com.aicode.feature.agent.presentation.component.ChatDrawerContent
import com.aicode.feature.agent.presentation.component.ChatHeader
import com.aicode.feature.agent.presentation.component.ProxyMenuModel
import com.aicode.feature.agent.presentation.component.SessionWorkflowMenuState
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.InstalledPlugin
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginManifest
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.plugin.domain.PluginStatus
import com.aicode.feature.plugin.domain.PluginUiEntry
import com.aicode.feature.plugin.domain.PluginUiSlots
import com.aicode.feature.plugin.domain.SemVer
import com.aicode.feature.plugin.runtime.PluginActions
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.plugin.runtime.PluginHostException
import com.aicode.feature.plugin.runtime.PluginInvocationContext
import com.aicode.feature.settings.domain.XrayError
import com.aicode.feature.settings.domain.XrayHealth
import com.aicode.feature.settings.domain.XrayLatency
import com.aicode.feature.settings.domain.XrayNodeOption
import com.aicode.feature.settings.domain.XrayState
import com.aicode.feature.settings.presentation.component.SettingsSection
import com.aicode.feature.settings.presentation.component.SettingsShortcut
import com.aicode.feature.settings.presentation.component.XrayProxyCard
import com.aicode.feature.settings.presentation.component.menuParent
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.time.Duration
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w400dp-h900dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class PluginMenuSpacingTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test(timeout = 30_000)
    fun emptyProblemsEmitNoLayoutEvenWithAModifierAndRealErrorsRemainVisible(): Unit = render {
        var problems by mutableStateOf(emptyList<PluginProblem>())
        screen = {
            Column {
                Text("Before", Modifier.testTag("before"))
                PluginProblems(problems, Modifier.testTag("problems").padding(horizontal = 16.dp))
                Text("After", Modifier.testTag("after"))
            }
        }
        settle()
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "problems" })
        assertEquals(tag("before").bounds().bottom, tag("after").bounds().top, 0f)
        problems = listOf(PluginProblem("ACTION_FAILED", R.string.plugin_error_runtime, "Real error detail"))
        settle()
        assertTrue(tag("problems").size.height > 16)
        assertTrue(hasText(label(R.string.plugin_error_runtime)))
        assertTrue(hasText(label(R.string.plugin_error_detail, "ACTION_FAILED", "Real error detail")))
        assertTrue(tag("after").bounds().top > tag("before").bounds().bottom)
    }

    @Test(timeout = 30_000)
    fun actualHeaderHasSix48dpRowsWithoutTheEmptySlotGapAndReusesIts12dpPopupForSpeed(): Unit = render {
        val fixture = SlotFixture()
        fixture.snapshot.value = PluginSnapshot()
        val selected = mutableListOf<SpeedTier>()
        screen = {
            CompositionLocalProvider(LocalPluginSlotHost provides fixture.host) {
                ChatHeader("Session", null, 0, 0, {}, {}, {}, {}, onSpeedTierChange = { selected += it })
            }
        }
        settle()
        clickDescription(label(R.string.chat_more_actions))
        val popup = popupViews().single()
        assertMainMenuRows()
        assertPopupRadius(popup, 12f)
        clickText(speedEntry())
        assertSame(popup, popupViews().single())
        assertTrue(hasText(label(R.string.speed_tier_menu_back)))
        assertFalse(hasText(label(R.string.plugin_project_tools)))
        assertPopupRadius(popup, 12f)
        clickText(label(R.string.speed_tier_menu_back))
        assertSame(popup, popupViews().single())
        assertMainMenuRows()
        clickText(speedEntry())
        clickText(label(R.string.speed_tier_standard))
        assertEquals(listOf(SpeedTier.STANDARD), selected)
        assertTrue(popupViews().isEmpty())
    }

    @Test(timeout = 30_000)
    fun proxyAddsSeventh48dpRowAndReusesRoundedPopupWithLiveTitles(): Unit = render {
        val name = "North station ".repeat(24).trimEnd()
        val fixture = ProxyFixture(XrayState(nodes = listOf(XrayNodeOption("north", name, "1 · $name")), selectedId = "north"))
        val popup = openHeader(fixture)
        val labels = listOf(label(R.string.chat_new_session), label(R.string.chat_open_git), label(R.string.chat_open_terminal),
            label(R.string.plugin_project_tools), speedEntry(), label(R.string.proxy_title), label(R.string.speed_tier_open_mcp))
        val rows = labels.map { clickable(text(it)) }
        assertEquals(7, rows.distinctBy { it.id }.size)
        rows.forEach { assertEquals(48, it.size.height) }
        rows.zipWithNext().forEach { (before, after) -> assertEquals(before.bounds().bottom, after.bounds().top, 0.5f) }
        assertEquals(listOf(label(R.string.proxy_title)), tag("proxy-menu-entry").texts())
        assertFalse(tag("proxy-menu-entry").config[SemanticsProperties.Selected])
        assertFalse(hasText(name))
        assertPopupRadius(popup, 12f)

        fixture.manualActive = true
        settle()
        assertEquals(listOf(label(R.string.proxy_manual_title)), tag("proxy-menu-entry").texts())
        assertTrue(tag("proxy-menu-entry").config[SemanticsProperties.Selected])
        fixture.manualActive = false
        fixture.state = fixture.state.copy(running = true)
        settle()
        assertEquals(listOf(name), tag("proxy-menu-entry").texts())
        assertTrue(tag("proxy-menu-entry").config[SemanticsProperties.Selected])
        assertEquals(48, tag("proxy-menu-entry").size.height)
        assertSingleLineEllipsis(name)
        click(tag("proxy-menu-entry"))
        assertSame(popup, popupViews().single())
        assertPopupRadius(popup, 12f)
        assertFalse(hasText(speedEntry()))
        assertEquals(listOf(name), tag("proxy-menu-back").texts())
        assertEquals(listOf("1 · $name"), tag("proxy-menu-node-north").texts())
        assertEquals(220, tag("proxy-menu-back").size.width)
        assertEquals(48, tag("proxy-menu-nodes").size.height)
        assertEquals(48, tag("proxy-menu-node-north").size.height)
        assertSingleLineEllipsis(name)
        assertSingleLineEllipsis("1 · $name")
        clickDescription(label(R.string.common_back))
        assertSame(popup, popupViews().single())
        assertEquals(listOf(name), tag("proxy-menu-entry").texts())
        assertTrue(fixture.actions.isEmpty())
        clickText(label(R.string.speed_tier_open_mcp))
        assertEquals(listOf("mcp"), fixture.actions)
        assertTrue(popupViews().isEmpty())
    }

    @Test(timeout = 30_000)
    fun runningNodeLengthDoesNotChangeTheMainMenuWidth(): Unit = render {
        val name = "Singapore direct line 4 AWS ".repeat(16).trimEnd()
        val options = listOf(XrayNodeOption("a", "East"), XrayNodeOption("b", name))
        val fixture = ProxyFixture(XrayState(nodes = options, selectedId = "a", running = true))
        val popup = openHeader(fixture)
        val width = popup.width
        fixture.state = fixture.state.copy(selectedId = "b")
        settle()
        assertEquals(width, popup.width)
        assertEquals(width, tag("proxy-menu-entry").size.width)
        assertSingleLineEllipsis(name)
        click(tag("proxy-menu-entry"))
        assertEquals(220, tag("proxy-menu-back").size.width)
        click(tag("proxy-menu-back"))
        assertEquals(width, popup.width)
    }

    @Test(timeout = 30_000)
    fun proxyPreselectsByIdTogglesOnceAndFollowsConfirmedRunningNode(): Unit = render {
        val options = listOf(XrayNodeOption("a", "West", "1 · West"), XrayNodeOption("b", "West", "2 · West"),
            XrayNodeOption("c", "East"))
        val fixture = ProxyFixture(XrayState(nodes = options, selectedId = "a"))
        val popup = openHeader(fixture)
        click(tag("proxy-menu-entry"))
        assertEquals(listOf(label(R.string.proxy_title)), tag("proxy-menu-back").texts())
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "proxy-menu-manual" })
        assertFalse(hasText(label(R.string.proxy_manual_title)))
        val toggle = nodes().single { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch }
        assertEquals(tag("proxy-menu-xray").id, toggle.id)
        assertEquals(clickable(text(label(R.string.proxy_xray_title))).id, toggle.id)
        assertEquals(ToggleableState.Off, toggle.config[SemanticsProperties.ToggleableState])
        assertTrue(hasText(label(R.string.proxy_menu_stopped)))
        assertEquals(true, tag("proxy-menu-node-a").config[SemanticsProperties.Selected])
        assertEquals(false, tag("proxy-menu-node-b").config[SemanticsProperties.Selected])
        click(tag("proxy-menu-node-a"))
        assertTrue(fixture.actions.isEmpty())
        clickText("2 · West")
        assertEquals(listOf("select:b"), fixture.actions)
        fixture.state = fixture.state.copy(selectedId = "b")
        fixture.manualActive = true
        settle()
        assertEquals(true, tag("proxy-menu-node-b").config[SemanticsProperties.Selected])
        assertEquals(listOf(label(R.string.proxy_manual_title)), tag("proxy-menu-back").texts())
        assertEquals(tag("proxy-menu-back").id, clickable(text(label(R.string.proxy_manual_title))).id)
        clickText(label(R.string.proxy_xray_title))
        assertEquals(listOf("select:b", "start"), fixture.actions)
        fixture.state = fixture.state.copy(running = true)
        settle()
        assertEquals(listOf("West"), tag("proxy-menu-back").texts())
        assertEquals(ToggleableState.On, tag("proxy-menu-xray").config[SemanticsProperties.ToggleableState])
        assertTrue(hasText(label(R.string.proxy_xray_running)))
        assertFalse(hasText(label(R.string.proxy_manual_title)))
        click(tag("proxy-menu-node-c"))
        assertEquals(listOf("select:b", "start", "select:c"), fixture.actions)
        fixture.state = fixture.state.copy(busy = true, switching = true)
        settle()
        assertEquals(listOf("West"), tag("proxy-menu-back").texts())
        assertEquals(true, tag("proxy-menu-node-b").config[SemanticsProperties.Selected])
        assertEquals(false, tag("proxy-menu-node-c").config[SemanticsProperties.Selected])
        fixture.state = fixture.state.copy(selectedId = "c", busy = false, switching = false)
        settle()
        assertEquals(listOf("East"), tag("proxy-menu-back").texts())
        assertEquals(true, tag("proxy-menu-node-c").config[SemanticsProperties.Selected])
        click(tag("proxy-menu-xray"))
        assertEquals(listOf("select:b", "start", "select:c", "stop"), fixture.actions)
        fixture.state = fixture.state.copy(running = false)
        settle()
        assertSame(popup, popupViews().single())
        assertEquals(listOf(label(R.string.proxy_manual_title)), tag("proxy-menu-back").texts())
        assertTrue(hasText(label(R.string.proxy_menu_stopped)))
        click(tag("proxy-menu-back"))
        assertEquals(listOf(label(R.string.proxy_manual_title)), tag("proxy-menu-entry").texts())
        fixture.manualActive = false
        settle()
        assertEquals(listOf(label(R.string.proxy_title)), tag("proxy-menu-entry").texts())
    }

    @Test(timeout = 30_000)
    fun proxyLocksControlsWhileBusyTestingOrSwitchingAndShowsErrors(): Unit = render {
        val base = XrayState(nodes = listOf(XrayNodeOption("a", "West"), XrayNodeOption("b", "East")), selectedId = "a")
        val fixture = ProxyFixture(base)
        val popup = openHeader(fixture)
        click(tag("proxy-menu-entry"))
        for ((state, status) in listOf(
            base.copy(busy = true) to R.string.proxy_menu_busy,
            base.copy(testing = true) to R.string.proxy_testing,
            base.copy(running = true, switching = true) to R.string.proxy_menu_switching
        )) {
            fixture.state = state
            settle()
            assertTrue(hasText(label(status)))
            tryDisabledClick("proxy-menu-xray")
            tryDisabledClick("proxy-menu-node-a")
            tryDisabledClick("proxy-menu-node-b")
            tryDisabledClick("proxy-menu-test-all")
            assertTrue(fixture.actions.isEmpty())
        }
        fixture.state = base.copy(running = true, busy = true, switching = true, error = XrayError.START)
        settle()
        assertTrue(hasText(label(R.string.proxy_menu_switching)))
        assertFalse(hasText(label(R.string.proxy_xray_error_start)))
        fixture.state = base.copy(running = true, error = XrayError.SWITCH_RESTORED)
        settle()
        assertTrue(hasText(label(R.string.proxy_xray_error_switch_restored)))
        assertEquals(listOf("West"), tag("proxy-menu-back").texts())
        assertEquals(true, tag("proxy-menu-node-a").config[SemanticsProperties.Selected])
        fixture.state = base.copy(error = XrayError.BATCH_INCOMPLETE)
        settle()
        assertTrue(hasText(label(R.string.proxy_xray_batch_incomplete)))
        fixture.state = base.copy(error = XrayError.NETWORK_CHANGED)
        settle()
        assertTrue(hasText(label(R.string.proxy_xray_test_network_changed)))
        fixture.state = base.copy(error = XrayError.START)
        settle()
        assertSame(popup, popupViews().single())
        assertTrue(hasText(label(R.string.proxy_xray_error_start)))
        assertFalse(tag("proxy-menu-xray").config.contains(SemanticsProperties.Disabled))
        assertFalse(tag("proxy-menu-node-b").config.contains(SemanticsProperties.Disabled))
        assertFalse(tag("proxy-menu-test-all").config.contains(SemanticsProperties.Disabled))
        val outside = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
        try {
            assertTrue(popup.onTouchEvent(outside))
        } finally {
            outside.recycle()
        }
        settle()
        assertTrue(popupViews().isEmpty())
        assertTrue(fixture.actions.isEmpty())
    }

    @Test(timeout = 30_000)
    fun proxyEmptyAndUnreadableStatesGuideToSettingsAndDismissPopup(): Unit = render {
        val fixture = ProxyFixture(XrayState(busy = true, unreadable = true))
        openHeader(fixture)
        click(tag("proxy-menu-entry"))
        assertTrue(hasText(label(R.string.proxy_menu_busy)))
        assertFalse(hasText(label(R.string.proxy_xray_unreadable)))
        assertFalse(hasText(label(R.string.proxy_xray_empty)))
        assertFalse(hasText(label(R.string.proxy_xray_add)))
        tryDisabledClick("proxy-menu-test-all")
        fixture.state = XrayState(nodes = listOf(XrayNodeOption("cached", "West")), selectedId = "cached", unreadable = true)
        settle()
        tryDisabledClick("proxy-menu-test-all")
        fixture.state = XrayState()
        settle()
        assertTrue(hasText(label(R.string.proxy_xray_empty)))
        assertTrue(tag("proxy-menu-xray").config.contains(SemanticsProperties.Disabled))
        assertFalse(hasText(label(R.string.proxy_menu_nodes)))
        tryDisabledClick("proxy-menu-test-all")
        assertTrue(fixture.actions.isEmpty())
        clickText(label(R.string.proxy_xray_add))
        assertEquals(listOf("settings"), fixture.actions)
        assertTrue(popupViews().isEmpty())
        fixture.state = XrayState(unreadable = true)
        clickDescription(label(R.string.chat_more_actions))
        click(tag("proxy-menu-entry"))
        assertTrue(hasText(label(R.string.proxy_xray_unreadable)))
        assertTrue(hasText(label(R.string.proxy_xray_recover)))
        assertFalse(hasText(label(R.string.proxy_xray_add)))
        assertFalse(hasText(label(R.string.proxy_xray_empty)))
        assertTrue(tag("proxy-menu-xray").config.contains(SemanticsProperties.Disabled))
        tryDisabledClick("proxy-menu-test-all")
        assertEquals(listOf("settings"), fixture.actions)
        clickText(label(R.string.proxy_menu_settings))
        assertEquals(listOf("settings", "settings"), fixture.actions)
        assertTrue(popupViews().isEmpty())
    }

    @Test(timeout = 30_000)
    fun proxyTestAllRunsOnceWithoutClosingAndReportsCompletedNodes(): Unit = render {
        val options = listOf(XrayNodeOption("a", "West"), XrayNodeOption("b", "East"), XrayNodeOption("c", "South"))
        val base = XrayState(nodes = options, selectedId = "a")
        val fixture = ProxyFixture(base)
        val popup = openHeader(fixture)
        click(tag("proxy-menu-entry"))
        val button = tag("proxy-menu-test-all", merged = true)
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertEquals(listOf(label(R.string.proxy_menu_test_all)), button.texts())
        assertTrue(fixture.actions.isEmpty())
        click(button)
        assertEquals(listOf("test-all"), fixture.actions)
        assertSame(popup, popupViews().single())

        val testing = base.copy(busy = true, testing = true, testingAll = true)
        fixture.state = testing
        settle()
        assertEquals(listOf(label(R.string.proxy_menu_test_progress, 0, 3)), tag("proxy-menu-test-all", merged = true).texts())
        tryDisabledClick("proxy-menu-test-all")
        tryDisabledClick("proxy-menu-xray")
        tryDisabledClick("proxy-menu-node-b")
        assertEquals(listOf("test-all"), fixture.actions)
        val partial = mapOf("c" to XrayLatency.Failed, "a" to XrayLatency.Measured(73L))
        fixture.state = testing.copy(latencies = partial)
        settle()
        assertFalse(hasText(label(R.string.proxy_menu_test_progress, 0, 3)))
        assertEquals(listOf(label(R.string.proxy_menu_test_progress, 2, 3)), tag("proxy-menu-test-all", merged = true).texts())
        assertEquals(listOf(label(R.string.proxy_menu_latency, 73L)), tag("proxy-menu-latency-a").texts())
        assertEquals(listOf(label(R.string.proxy_menu_failed)), tag("proxy-menu-latency-c").texts())
        assertEquals(listOf("East"), tag("proxy-menu-node-b").texts())
        tryDisabledClick("proxy-menu-test-all")
        fixture.state = testing.copy(latencies = partial, pendingLatencies = mapOf("b" to XrayLatency.Interrupted))
        settle()
        assertEquals(listOf(label(R.string.proxy_menu_test_progress, 3, 3)), tag("proxy-menu-test-all", merged = true).texts())
        assertEquals(listOf(label(R.string.proxy_menu_interrupted)), tag("proxy-menu-latency-b").texts())
        assertEquals(listOf(label(R.string.proxy_menu_latency, 73L)), tag("proxy-menu-latency-a").texts())
        assertEquals(listOf(label(R.string.proxy_menu_failed)), tag("proxy-menu-latency-c").texts())
        tryDisabledClick("proxy-menu-test-all")
        fixture.state = base.copy(latencies = partial + ("b" to XrayLatency.Timeout))
        settle()
        assertFalse(hasText(label(R.string.proxy_menu_test_progress, 2, 3)))
        assertFalse(hasText(label(R.string.proxy_menu_test_progress, 3, 3)))
        assertEquals(listOf(label(R.string.proxy_menu_timeout)), tag("proxy-menu-latency-b").texts())
        fixture.state = base.copy(latencies = partial + ("b" to XrayLatency.BadResponse))
        settle()
        assertEquals(listOf(label(R.string.proxy_menu_bad_response)), tag("proxy-menu-latency-b").texts())
        assertEquals(listOf(label(R.string.proxy_menu_test_all)), tag("proxy-menu-test-all", merged = true).texts())
        assertFalse(tag("proxy-menu-test-all").config.contains(SemanticsProperties.Disabled))
        assertEquals(listOf("test-all"), fixture.actions)
        assertSame(popup, popupViews().single())
    }

    @Test(timeout = 30_000)
    fun proxyLatencyBadgesFollowNodeIdsAndAlignWithSwitchBesideEllipsizedNames(): Unit = render {
        val name = "Long station ".repeat(24).trimEnd()
        val options = listOf(XrayNodeOption("b", name, "1 · $name"), XrayNodeOption("a", name, "2 · $name"),
            XrayNodeOption("c", "South"))
        val results = mapOf("c" to XrayLatency.Failed, "b" to XrayLatency.Timeout, "a" to XrayLatency.Measured(1234L))
        val fixture = ProxyFixture(XrayState(nodes = options, selectedId = "b", latencies = results))
        openHeader(fixture)
        click(tag("proxy-menu-entry"))
        val toggle = tag("proxy-menu-switch")
        assertEquals(tag("proxy-menu-xray").id, clickable(toggle).id)
        val expected = mapOf("a" to label(R.string.proxy_menu_latency, 1234L), "b" to label(R.string.proxy_menu_timeout),
            "c" to label(R.string.proxy_menu_failed))
        for (node in options) {
            val row = tag("proxy-menu-node-${node.id}")
            val badge = tag("proxy-menu-latency-${node.id}")
            assertEquals(48, row.size.height)
            assertEquals(listOf(expected.getValue(node.id)), badge.texts())
            assertEquals(row.id, clickable(badge).id)
            assertTrue(badge.size.width > 0 && badge.size.height > 0)
            assertTrue(text(node.label).bounds().right <= badge.bounds().left)
            assertEquals("Latency badge for ${node.id}", toggle.bounds().right, badge.bounds().right, 0.5f)
        }
        assertSingleLineEllipsis("1 · $name")
        assertSingleLineEllipsis("2 · $name")
    }

    @Test(timeout = 30_000)
    fun proxyHealthStatesExposeRetryAndKeepTheRunningRouteStoppable(): Unit = render {
        val fixture = ProxyFixture(
            XrayState(
                running = true,
                nodes = listOf(XrayNodeOption("a", "West")),
                selectedId = "a",
                health = XrayHealth.OFFLINE
            )
        )
        openHeader(fixture)
        click(tag("proxy-menu-entry"))
        assertTrue(hasText(label(R.string.xray_health_status_offline)))
        assertFalse(hasText(label(R.string.proxy_xray_running)))
        fixture.state = fixture.state.copy(health = XrayHealth.CHECKING)
        settle()
        assertTrue(hasText(label(R.string.xray_health_status_checking)))
        assertFalse(hasText(label(R.string.xray_health_retry)))
        fixture.state = fixture.state.copy(health = XrayHealth.DEGRADED)
        settle()
        assertTrue(hasText(label(R.string.xray_health_status_degraded)))
        click(tag("proxy-menu-retry"))
        assertEquals(listOf("retry"), fixture.actions)

        fixture.state = fixture.state.copy(health = XrayHealth.RECOVERING, busy = false)
        settle()
        assertTrue(hasText(label(R.string.xray_health_status_recovering)))
        assertEquals(ToggleableState.On, tag("proxy-menu-xray").config[SemanticsProperties.ToggleableState])
        click(tag("proxy-menu-xray"))
        assertEquals(listOf("retry", "stop"), fixture.actions)

        fixture.state = fixture.state.copy(health = XrayHealth.FAILED, httpPort = null, socksPort = null)
        settle()
        assertTrue(hasText(label(R.string.xray_health_status_failed)))
        assertEquals(220, tag("proxy-menu-back").size.width)
        assertEquals(ToggleableState.On, tag("proxy-menu-xray").config[SemanticsProperties.ToggleableState])
        assertFalse(hasText(label(R.string.proxy_menu_stopped)))
        click(tag("proxy-menu-retry"))
        click(tag("proxy-menu-xray"))
        assertEquals(listOf("retry", "stop", "retry", "stop"), fixture.actions)
    }

    @Test(timeout = 30_000)
    fun xraySettingsKeepDetailsFoldedAndConfirmDeletionWithoutSelectingTheNode(): Unit = render {
        val longName = "West coast direct transit ".repeat(20).trimEnd()
        val state = XrayState(
            nodes = listOf(XrayNodeOption("a", longName), XrayNodeOption("b", "East")),
            selectedId = "a", running = true, httpPort = 18080, socksPort = 11080,
            latencyMs = 42, routeChecks = true, backupId = "b"
        )
        val actions = mutableListOf<String>()
        screen = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                XrayProxyCard(
                    state = state, onAdd = {}, onReplace = { _, _ -> }, onDelete = { actions += "delete:$it" },
                    onDeleteNodes = { error("Expected single deletion") },
                    onSelect = { actions += "select:$it" }, onStart = {}, onStop = { actions += "stop" }, onTestLatency = {}
                )
            }
        }
        settle()
        assertSingleLineEllipsis(longName)
        assertTrue(hasText(label(R.string.proxy_xray_latency, 42L)))
        val ports = label(R.string.proxy_xray_ports, 18080, 11080)
        assertFalse(hasText(ports))
        click(tag("xray-details"))
        assertTrue(hasText(ports))
        assertTrue(hasText(label(R.string.proxy_xray_routing)))
        click(tag("xray-details"))
        assertFalse(hasText(ports))
        click(tag("xray-manage"))
        tryDisabledClick("xray-delete-a")
        assertTrue(hasText(label(R.string.proxy_xray_active_hint)))
        assertTrue(hasText(label(R.string.xray_health_backup_title)))
        click(tag("xray-delete-b"))
        assertTrue(hasText(label(R.string.proxy_xray_delete_selected_message, "East")))
        clickText(label(R.string.common_cancel))
        assertTrue(actions.isEmpty())
        assertTrue(hasText(label(R.string.proxy_xray_active_hint)))
        assertFalse(hasText(label(R.string.proxy_xray_delete_title)))
        click(tag("xray-delete-b"))
        clickText(label(R.string.common_delete))
        assertEquals(listOf("delete:b"), actions)
    }

    @Test(timeout = 30_000)
    fun xraySettingsAllowDeletingTheStoppedSelectionAndPickingAnotherNode(): Unit = render {
        val actions = mutableListOf<String>()
        val state = XrayState(nodes = listOf(XrayNodeOption("a", "West"), XrayNodeOption("b", "East")), selectedId = "a")
        screen = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                XrayProxyCard(
                    state = state, onAdd = {}, onReplace = { _, _ -> }, onDelete = { actions += "delete:$it" },
                    onDeleteNodes = { error("Expected single deletion") },
                    onSelect = { actions += "select:$it" }, onStart = { actions += "start" }, onStop = {}, onTestLatency = {}
                )
            }
        }
        settle()
        click(tag("xray-manage"))
        assertTrue(hasText(label(R.string.proxy_xray_replace)))
        assertTrue(clickable(text("West")).config[SemanticsProperties.Selected])
        clickText("East")
        assertEquals(listOf("select:b"), actions)
        click(tag("xray-manage"))
        click(tag("xray-delete-a"))
        clickText(label(R.string.common_delete))
        assertEquals(listOf("select:b", "delete:a"), actions)
    }

    @Test(timeout = 30_000)
    fun xrayBatchDeleteExcludesRunningNodeAndConfirmsTheCheckedIdsOnce(): Unit = render {
        val state = XrayState(
            nodes = listOf(XrayNodeOption("a", "West", "1 · West"), XrayNodeOption("b", "East", "2 · East"),
                XrayNodeOption("c", "East", "3 · East")),
            selectedId = "a", running = true, routeChecks = true, backupId = "b"
        )
        val batches = mutableListOf<Set<String>>()
        openNodeManager({ state }) { batches += it }
        clickText(label(R.string.common_select_mode))
        assertTrue(hasText(label(R.string.proxy_xray_selection_hint)))
        assertTrue(hasText(label(R.string.xray_health_backup_title)))
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton })
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "xray-delete-b" })
        tryDisabledClick("xray-check-a")
        tryDisabledClick("xray-delete-selected")
        assertTrue(hasText(label(R.string.common_selected_count, 0)))
        assertEquals(Role.Checkbox, clickable(text("2 · East")).config[SemanticsProperties.Role])
        clickText("2 · East")
        assertTrue(hasText(label(R.string.common_selected_count, 1)))
        clickText(label(R.string.common_select_all))
        assertEquals(ToggleableState.Off, tag("xray-check-a").config[SemanticsProperties.ToggleableState])
        assertEquals(ToggleableState.On, tag("xray-check-b").config[SemanticsProperties.ToggleableState])
        assertEquals(ToggleableState.On, tag("xray-check-c").config[SemanticsProperties.ToggleableState])
        assertTrue(hasText(label(R.string.common_selected_count, 2)))
        clickText(label(R.string.common_deselect_all))
        assertTrue(hasText(label(R.string.common_selected_count, 0)))
        tryDisabledClick("xray-delete-selected")
        clickText(label(R.string.common_select_all))
        clickText(label(R.string.common_batch_delete))
        assertTrue(hasText(label(R.string.proxy_xray_batch_delete_title, 2)))
        assertFalse(hasText("1 · West"))
        assertTrue(hasText("2 · East"))
        assertTrue(hasText("3 · East"))
        clickText(label(R.string.common_cancel))
        assertTrue(batches.isEmpty())
        assertTrue(hasText(label(R.string.common_selected_count, 2)))
        click(tag("xray-delete-selected"))
        val confirm = clickable(text(label(R.string.common_delete)))
        repeat(2) { requireNotNull(confirm.config[SemanticsActions.OnClick].action).invoke() }
        settle()
        assertEquals(listOf(setOf("b", "c")), batches)
        assertTrue(hasText(label(R.string.proxy_xray_manage, 3)))
    }

    @Test(timeout = 30_000)
    fun xrayBatchExitAndStateChangesDiscardSelectionAndPendingConfirmation(): Unit = render {
        var state by mutableStateOf(XrayState(
            nodes = listOf(XrayNodeOption("a", "West"), XrayNodeOption("b", "East")), selectedId = "a"
        ))
        openNodeManager({ state }) { error("Stale batch") }
        clickText(label(R.string.common_select_mode))
        assertFalse(hasText(label(R.string.proxy_xray_replace)))
        clickText("West")
        assertEquals(ToggleableState.On, tag("xray-check-a").config[SemanticsProperties.ToggleableState])
        clickText(label(R.string.proxy_xray_exit_selection))
        assertTrue(hasText(label(R.string.proxy_xray_replace)))
        assertTrue(clickable(text("West")).config[SemanticsProperties.Selected])
        clickText(label(R.string.common_select_mode))
        assertTrue(hasText(label(R.string.common_selected_count, 0)))
        clickText(label(R.string.common_select_all))
        click(tag("xray-delete-selected"))
        assertTrue(hasText(label(R.string.proxy_xray_batch_delete_title, 2)))
        state = state.copy(running = true)
        settle()
        assertFalse(hasText(label(R.string.proxy_xray_batch_delete_title, 2)))
        click(tag("xray-manage"))
        clickText(label(R.string.common_select_mode))
        assertTrue(hasText(label(R.string.common_selected_count, 0)))
        tryDisabledClick("xray-check-a")
        clickText("East")
        click(tag("xray-delete-selected"))
        assertTrue(hasText(label(R.string.proxy_xray_batch_delete_title, 1)))
        state = state.copy(nodes = state.nodes.take(1))
        settle()
        assertFalse(hasText(label(R.string.proxy_xray_batch_delete_title, 1)))
        click(tag("xray-manage"))
        assertTrue(clickable(text(label(R.string.common_select_mode))).config.contains(SemanticsProperties.Disabled))
    }

    @Test(timeout = 30_000)
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun xrayBatchCanReviewAndDeleteAllStoppedNodesOnNarrowScreen(): Unit = render(
        width = 320, height = 640, fontScale = 1.5f
    ) {
        val options = List(64) { XrayNodeOption("id-$it", "Station $it") }
        val batches = mutableListOf<Set<String>>()
        openNodeManager({ XrayState(nodes = options, selectedId = "id-0") }) { batches += it }
        clickText(label(R.string.common_select_mode))
        clickText(label(R.string.common_select_all))
        assertTrue(hasText(label(R.string.common_selected_count, 64)))
        assertEquals(1.5f, tag("xray-delete-selected").layoutInfo.density.fontScale, 0f)
        for (resource in listOf(R.string.common_deselect_all, R.string.common_batch_delete, R.string.proxy_xray_exit_selection)) {
            val action = clickable(text(label(resource))).bounds()
            assertTrue(action.width > 0 && action.left >= 0 && action.right <= 320f)
        }
        click(tag("xray-delete-selected"))
        assertTrue(hasText(label(R.string.proxy_xray_batch_delete_title, 64)))
        assertTrue(hasText("Station 0"))
        assertTrue(hasText("Station 63"))
        val scroll = nodes().single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
        val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(range.maxValue() > 0f)
        assertTrue(requireNotNull(scroll.config[SemanticsActions.ScrollBy].action).invoke(0f, range.maxValue()))
        settle()
        assertTrue(range.value() > 0f)
        assertTrue(batches.isEmpty())
        clickText(label(R.string.common_delete))
        assertEquals(listOf(options.map { it.id }.toSet()), batches)
    }

    @Test(timeout = 30_000)
    fun unreadableXrayStoreRequiresAnExplicitClearAndNeverShowsNodeActions(): Unit = render {
        val deleted = mutableListOf<String?>()
        screen = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                XrayProxyCard(
                    state = XrayState(unreadable = true, error = XrayError.STORAGE),
                    onAdd = {}, onReplace = { _, _ -> }, onDelete = { deleted.add(it) },
                    onDeleteNodes = { error("Expected damaged store cleanup") }, onSelect = {},
                    onStart = {}, onStop = {}, onTestLatency = {}
                )
            }
        }
        settle()
        assertFalse(hasText(label(R.string.proxy_xray_add)))
        assertFalse(hasText(label(R.string.proxy_xray_replace)))
        assertFalse(hasText(label(R.string.common_select_mode)))
        clickText(label(R.string.common_delete))
        assertTrue(hasText(label(R.string.proxy_xray_delete_damaged_message)))
        clickText(label(R.string.common_cancel))
        assertTrue(deleted.isEmpty())
        clickText(label(R.string.common_delete))
        clickText(label(R.string.common_delete))
        assertEquals(listOf<String?>(null), deleted)
    }

    @Test(timeout = 30_000)
    fun settingsExposeHealthSwitchesAndBackupSelectionOnlyWhenChecksAreEnabled(): Unit = render {
        var state by mutableStateOf(
            XrayState(
                nodes = listOf(XrayNodeOption("a", "West"), XrayNodeOption("b", "East")),
                selectedId = "a"
            )
        )
        screen = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                XrayProxyCard(
                    state = state,
                    onAdd = {}, onReplace = { _, _ -> }, onDelete = {}, onDeleteNodes = {}, onSelect = {},
                    onStart = {}, onStop = {}, onTestLatency = {},
                    onSetEnhancedKeepalive = { state = state.copy(enhancedKeepalive = it) },
                    onSetRouteChecks = { state = state.copy(routeChecks = it) },
                    onSetBackup = { state = state.copy(backupId = it) },
                    onSetRestoreOnOpen = { state = state.copy(restoreOnOpen = it) }
                )
            }
        }
        settle()
        assertEquals(ToggleableState.Off, tag("xray-health-enhanced-keepalive").config[SemanticsProperties.ToggleableState])
        assertEquals(ToggleableState.Off, tag("xray-health-route-checks").config[SemanticsProperties.ToggleableState])
        assertEquals(ToggleableState.Off, tag("xray-health-restore-on-open").config[SemanticsProperties.ToggleableState])
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "xray-health-backup" })
        click(tag("xray-health-enhanced-keepalive"))
        assertTrue(state.enhancedKeepalive)
        click(tag("xray-health-restore-on-open"))
        assertTrue(state.restoreOnOpen)
        click(tag("xray-health-route-checks"))
        assertTrue(state.routeChecks)
        assertTrue(hasText(label(R.string.xray_health_backup_none)))

        state = state.copy(running = true, httpPort = 18080, socksPort = 11080)
        settle()
        click(tag("xray-health-backup"))
        state = state.copy(health = XrayHealth.CHECKING)
        settle()
        assertFalse(hasText("West"))
        assertTrue(hasText("East"))
        assertFalse(hasText(label(R.string.common_select_mode)))
        state = state.copy(health = XrayHealth.DEGRADED)
        settle()
        assertTrue(clickable(text(label(R.string.xray_health_backup_none))).config[SemanticsProperties.Selected])
        clickText("East")
        assertEquals("b", state.backupId)
        assertEquals("a", state.selectedId)
        assertTrue(hasText("East"))

        click(tag("xray-health-backup"))
        assertTrue(clickable(text("East")).config[SemanticsProperties.Selected])
        clickText(label(R.string.xray_health_backup_none))
        assertNull(state.backupId)
        click(tag("xray-health-route-checks"))
        assertFalse(state.routeChecks)
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "xray-health-backup" })
    }

    @Test(timeout = 30_000)
    fun settingsShowLiveHealthAndKeepStopAvailableWithoutProxyPorts(): Unit = render {
        var state by mutableStateOf(XrayState(
            nodes = listOf(XrayNodeOption("a", "West")), selectedId = "a", running = true
        ))
        val actions = mutableListOf<String>()
        screen = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                XrayProxyCard(
                    state = state,
                    onAdd = {}, onReplace = { _, _ -> }, onDelete = {}, onDeleteNodes = {}, onSelect = {},
                    onStart = { actions += "start" }, onStop = { actions += "stop" },
                    onTestLatency = { actions += "test" }, onRetry = { actions += "retry" }
                )
            }
        }
        settle()
        assertTrue(hasText(label(R.string.proxy_xray_running)))
        assertFalse(hasText(label(R.string.xray_health_retry)))
        for ((health, status) in listOf(
            XrayHealth.OFFLINE to R.string.xray_health_status_offline,
            XrayHealth.CHECKING to R.string.xray_health_status_checking,
            XrayHealth.DEGRADED to R.string.xray_health_status_degraded,
            XrayHealth.RECOVERING to R.string.xray_health_status_recovering,
            XrayHealth.FAILED to R.string.xray_health_status_failed
        )) {
            state = state.copy(health = health)
            settle()
            assertTrue(hasText(label(status)))
            assertFalse(hasText(label(R.string.proxy_xray_running)))
            assertFalse(hasText(label(R.string.proxy_xray_start)))
            if (health == XrayHealth.DEGRADED || health == XrayHealth.FAILED) {
                clickText(label(R.string.xray_health_retry))
            }
            if (health == XrayHealth.RECOVERING || health == XrayHealth.FAILED) {
                assertFalse(hasText(label(R.string.proxy_xray_routing)))
                clickText(label(R.string.proxy_xray_stop))
            }
        }
        assertEquals(listOf("retry", "stop", "retry", "stop"), actions)
        state = state.copy(running = false, health = XrayHealth.NORMAL)
        settle()
        assertTrue(hasText(label(R.string.proxy_xray_stopped)))
        assertFalse(hasText(label(R.string.xray_health_retry)))
        clickText(label(R.string.proxy_xray_test))
        assertEquals("test", actions.last())
    }

    @Test(timeout = 30_000)
    fun proxyNodeListScrollsIndependentlyBetweenBackAndSettings(): Unit = render {
        val nodes = List(16) { XrayNodeOption("id-$it", "Node $it") }
        val fixture = ProxyFixture(XrayState(nodes = nodes, selectedId = "id-0"))
        openHeader(fixture)
        click(tag("proxy-menu-entry"))
        val back = tag("proxy-menu-back").bounds()
        val settings = tag("proxy-menu-settings").bounds()
        val button = tag("proxy-menu-test-all").bounds()
        val list = tag("proxy-menu-nodes")
        assertEquals(220, list.size.width)
        assertEquals(240, list.size.height)
        repeat(5) { index ->
            val row = tag("proxy-menu-node-id-$index")
            assertEquals(48, row.size.height)
            assertEquals(list.bounds().top + index * 48, row.bounds().top, 0.5f)
        }
        assertTrue(list.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
        assertTrue(requireNotNull(list.config[SemanticsActions.ScrollToIndex].action).invoke(15))
        settle()
        assertEquals(back, tag("proxy-menu-back").bounds())
        assertEquals(settings, tag("proxy-menu-settings").bounds())
        assertEquals(button, tag("proxy-menu-test-all").bounds())
        assertEquals(list.bounds().bottom, tag("proxy-menu-node-id-15").bounds().bottom, 0.5f)
        clickText("Node 15")
        assertEquals(listOf("select:id-15"), fixture.actions)
    }

    @Test
    fun proxyShortcutReturnsToChatWithoutChangingRegularSettingsOrMcpBack() {
        assertEquals(SettingsSection.Proxy, SettingsShortcut.Proxy.section)
        assertEquals(SettingsSection.Mcp, SettingsShortcut.Mcp.section)
        for (shortcut in SettingsShortcut.entries) {
            assertNull(shortcut.section.menuParent(shortcut, expanded = false))
            assertNull(shortcut.section.menuParent(shortcut, expanded = true))
            assertNull(shortcut.section.menuParent(null, expanded = true))
            assertEquals(SettingsSection.Menu, shortcut.section.menuParent(null, expanded = false))
        }
        assertNull(SettingsSection.Menu.menuParent(null, expanded = false))
    }

    @Test(timeout = 30_000)
    fun selectedSessionShowsItsWorkflowBetweenNewSessionAndGitAndSwitchesOnlyOnChoice(): Unit = render {
        val builtin = WorkflowDescriptor(AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID, "Agent")
        val review = WorkflowDescriptor("test.sample:review", "Review", pluginId = "test.sample")
        val edit = WorkflowDescriptor("test.sample:edit", "Edit", pluginId = "test.sample")
        val workflows = listOf(builtin, review, edit)
        var currentId by mutableStateOf(review.id)
        var sessionId by mutableStateOf<String?>("session")
        val selected = mutableListOf<String>()
        screen = {
            ChatHeader("Session", null, 0, 0, {}, {}, {}, {}, sessionId = sessionId,
                workflowMenu = SessionWorkflowMenuState(currentId, workflows, associated = true, busy = false, problem = null),
                onSelectWorkflow = { id -> selected += id; currentId = id })
        }
        settle()
        val entry = label(R.string.chat_workflow_label, review.displayName)
        assertFalse(hasText(entry))
        clickDescription(label(R.string.chat_more_actions))
        val popup = popupViews().single()
        val row = clickable(text(entry))
        assertEquals(48, row.size.height)
        assertEquals(clickable(text(label(R.string.chat_new_session))).bounds().bottom, row.bounds().top, 0.5f)
        assertEquals(row.bounds().bottom, clickable(text(label(R.string.chat_open_git))).bounds().top, 0.5f)

        clickText(entry)
        assertSame(popup, popupViews().single())
        assertTrue(hasText(label(R.string.chat_workflow_builtin)))
        assertTrue(hasText(review.displayName))
        assertTrue(hasText(edit.displayName))
        assertEquals(true, tag("session-workflow-${review.id}").config.getOrNull(SemanticsProperties.Selected))
        assertEquals(false, tag("session-workflow-${edit.id}").config.getOrNull(SemanticsProperties.Selected))
        assertTrue(selected.isEmpty())
        click(tag("session-workflow-${edit.id}"))
        assertEquals(listOf(edit.id), selected)
        assertTrue(popupViews().isEmpty())
        clickDescription(label(R.string.chat_more_actions))
        assertTrue(hasText(label(R.string.chat_workflow_label, edit.displayName)))
        sessionId = null
        settle()
        clickDescription(label(R.string.chat_more_actions))
        assertMainMenuRows()
    }

    @Test(timeout = 30_000)
    fun slotRuntimeErrorStaysVisibleAfterTheEntryListBecomesEmpty(): Unit = render {
        val fixture = SlotFixture()
        coEvery { fixture.gateway.captureContext(fixture.capture, null, null, null) } throws IllegalStateException("Context unavailable")
        screen = { CompositionLocalProvider(LocalPluginSlotHost provides fixture.host) { PluginSlotContent(PluginUiSlots.CHAT_HEADER_MENU) } }
        settle()
        clickText("Slot action")
        fixture.snapshot.value = PluginSnapshot()
        settle()
        assertFalse(hasText("Slot action"))
        assertTrue(hasText(label(R.string.plugin_error_context)))
        assertTrue(text(label(R.string.plugin_error_context)).size.height > 0)
    }

    @Test(timeout = 30_000)
    fun selectedActionAndItsResultSurviveAnEmptyContributionList(): Unit = render {
        val fixture = SlotFixture()
        val invocation = PluginInvocationContext(fixture.capture, null, "/workspace", null, temporaryFolder.newFolder("plugin-data"),
            emptyFlow(), sourceIdentity = "fixed-source") {}
        coEvery { fixture.gateway.captureContext(fixture.capture, null, null, null) } returns invocation
        coEvery { fixture.actions.invoke(fixture.capture, "action.run", any(), invocation) } returns JsonPrimitive("Finished")
        try {
            screen = { CompositionLocalProvider(LocalPluginSlotHost provides fixture.host) { PluginSlotContent(PluginUiSlots.CHAT_HEADER_MENU) } }
            settle()
            clickText("Slot action")
            fixture.snapshot.value = PluginSnapshot()
            settle()
            assertTrue(hasText(label(R.string.plugin_action_arguments)))
            clickText(label(R.string.plugin_run_action))
            assertTrue(hasText(label(R.string.plugin_action_result)))
            assertTrue(hasText(JsonPrimitive("Finished").toString()))
            coVerify(exactly = 1) { fixture.actions.invoke(fixture.capture, "action.run", any(), invocation) }
        } finally { invocation.close() }
    }

    @Test(timeout = 30_000)
    fun actualDrawerDefaultsToCollapsedCountsOnlyActiveEntriesAndScrollsWithin240dp(): Unit = render {
        val fixture = DrawerFixture(24)
        val active = fixture.snapshot.value.plugins.single()
        fixture.snapshot.value = fixture.snapshot.value.copy(plugins = listOf(active,
            active.copy(record = active.record.copy(id = "disabled.sample", enabled = false), status = PluginStatus.DISABLED),
            active.copy(record = active.record.copy(id = "untrusted.sample", trustHash = null))))
        screen = { fixture.Drawer() }
        settle()
        val header = label(R.string.plugins_drawer_group_count, 24)
        assertTrue(hasText(header))
        assertFalse(hasText("Drawer entry 0"))
        assertFalse(hasText("Drawer entry 23"))
        assertFalse(hasText("Other slot"))
        coVerify(exactly = 0) { fixture.gateway.captureContext(any(), any(), any(), any()) }
        clickText(header)
        assertTrue(hasText("Drawer entry 0"))
        assertFalse(hasText(fixture.id))
        val list = nodes().single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) && it.size.height == 240 }
        val range = list.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(range.maxValue() > 0f)
        val before = range.value()
        val headerBefore = text(header).bounds()
        assertTrue(requireNotNull(list.config[SemanticsActions.ScrollBy].action).invoke(0f, 400f))
        settle()
        assertTrue(range.value() > before)
        assertEquals(headerBefore, text(header).bounds())
        clickText(header)
        assertFalse(hasText("Drawer entry 0"))
        assertFalse(hasText("Drawer entry 23"))
    }

    @Test(timeout = 30_000)
    fun drawerExpansionRestoresFromSavedStateAndTracksNewCountsWithoutReopeningAllRows(): Unit = render {
        val fixture = DrawerFixture(2)
        var registry = SaveableStateRegistry(null) { true }
        val content: @Composable () -> Unit = {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { fixture.Drawer() }
        }
        screen = content
        settle()
        clickText(label(R.string.plugins_drawer_group_count, 2))
        assertTrue(hasText("Drawer entry 1"))
        val saved = registry.performSave()
        screen = {}
        settle()
        registry = SaveableStateRegistry(saved) { true }
        screen = content
        settle()
        assertTrue(hasText("Drawer entry 1"))
        val previous = fixture.snapshot.value
        fixture.snapshot.value = PluginSnapshot()
        settle()
        assertFalse(hasText(label(R.string.plugins_drawer_group_count, 2)))
        assertFalse(hasText("Drawer entry 1"))
        val plugin = previous.plugins.single()
        fixture.snapshot.value = previous.copy(plugins = listOf(plugin.copy(content = plugin.content.copy(
            uiEntries = plugin.content.uiEntries.filterNot { it.localId == "entry-1" }
        ))))
        settle()
        assertTrue(hasText(label(R.string.plugins_drawer_group_count, 1)))
        assertTrue(hasText("Drawer entry 0"))
        clickText(label(R.string.plugins_drawer_group_count, 1))
        assertFalse(hasText("Drawer entry 0"))
    }

    @Test(timeout = 30_000)
    fun drawerContextPermissionIsCheckedOnlyAtClickAndItsFailureSurvivesRemovedEntries(): Unit = render {
        val fixture = DrawerFixture(1)
        coEvery { fixture.gateway.captureContext(fixture.capture, null, null, null) } throws PluginHostException("CAPABILITY_DENIED", "Permission denied")
        screen = { fixture.Drawer() }
        settle()
        clickText(label(R.string.plugins_drawer_group_count, 1))
        coVerify(exactly = 0) { fixture.gateway.captureContext(any(), any(), any(), any()) }
        clickText("Drawer entry 0")
        assertTrue(hasText(label(R.string.plugin_error_context)))
        fixture.snapshot.value = PluginSnapshot()
        settle()
        assertFalse(hasText("Drawer entry 0"))
        assertTrue(hasText(label(R.string.plugin_error_context)))
        coVerify(exactly = 1) { fixture.gateway.captureContext(fixture.capture, null, null, null) }
        coVerify(exactly = 0) { fixture.actions.invoke(any(), any(), any(), any()) }
    }

    @Test(timeout = 30_000)
    fun aDrawerRowCannotOpenAnEntryMissingFromTheCurrentCapture(): Unit = render {
        val fixture = DrawerFixture(1)
        val replacement = PluginCapture(fixture.capture.record.copy(activationEpoch = 2), fixture.capture.manifest,
            PluginContent(), temporaryFolder.newFolder("replacement"), {}, {})
        every { fixture.manager.capture(fixture.id) } returns replacement
        screen = { fixture.Drawer() }
        settle()
        clickText(label(R.string.plugins_drawer_group_count, 1))
        clickText("Drawer entry 0")
        assertFalse(hasText(label(R.string.plugin_action_arguments)))
        coVerify(exactly = 0) { fixture.gateway.captureContext(any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.actions.invoke(any(), any(), any(), any()) }
    }

    @Test(timeout = 30_000)
    fun drawerActionKeepsTheClickSourceAndRechecksItBeforePermissionDispatch(): Unit = render {
        val fixture = DrawerFixture(1)
        var sourceCurrent = true
        val invocation = PluginInvocationContext(fixture.capture, null, "/click-workspace", null,
            temporaryFolder.newFolder("drawer-data"), emptyFlow(), sourceIdentity = "click-source") { check(sourceCurrent) }
        coEvery { fixture.gateway.captureContext(fixture.capture, null, null, null) } returns invocation
        try {
            screen = { fixture.Drawer() }
            settle()
            clickText(label(R.string.plugins_drawer_group_count, 1))
            clickText("Drawer entry 0")
            assertTrue(hasText(label(R.string.plugin_action_arguments)))
            sourceCurrent = false
            clickText(label(R.string.plugin_run_action))
            assertTrue(hasText(label(R.string.plugin_error_runtime)))
            coVerify(exactly = 1) { fixture.gateway.captureContext(fixture.capture, null, null, null) }
            coVerify(exactly = 0) { fixture.actions.invoke(any(), any(), any(), any()) }
        } finally { invocation.close() }
    }

    @Test(timeout = 30_000)
    fun settingsSlotHidesOnlyTheSourceSubtitleAndStillHonorsDisabledClicks(): Unit = render {
        val fixture = DrawerFixture(1)
        screen = { CompositionLocalProvider(LocalPluginSlotHost provides fixture.host) {
            PluginSlotContent(PluginUiSlots.SETTINGS_HELP, enabled = false)
        } }
        settle()
        assertTrue(hasText("Other slot"))
        assertFalse(hasText(fixture.id))
        assertFalse(generateSequence(text("Other slot")) { it.parent }.any { it.config.contains(SemanticsActions.OnClick) })
        coVerify(exactly = 0) { fixture.gateway.captureContext(any(), any(), any(), any()) }
        coVerify(exactly = 0) { fixture.actions.invoke(any(), any(), any(), any()) }
    }

    private class ProxyFixture(initial: XrayState) {
        var state by mutableStateOf(initial)
        var manualActive by mutableStateOf(false)
        val actions = mutableListOf<String>()

        @Composable fun Header() {
            ChatHeader("Session", null, 0, 0, {}, {}, {}, {},
                onOpenMcp = { actions += "mcp" },
                proxyMenu = {
                    ProxyMenuModel(
                        state = state,
                        manualActive = manualActive,
                        onStart = { actions += "start" },
                        onStop = { actions += "stop" },
                        onSelect = { actions += "select:$it" },
                        onTestAll = { actions += "test-all" },
                        onOpenSettings = { actions += "settings" },
                        onRetry = { actions += "retry" }
                    )
                })
        }
    }

    private fun Ui.openNodeManager(state: () -> XrayState, onDeleteNodes: (Set<String>) -> Unit) {
        screen = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                XrayProxyCard(
                    state = state(), onAdd = {}, onReplace = { _, _ -> },
                    onDelete = { error("Expected batch deletion") }, onDeleteNodes = onDeleteNodes,
                    onSelect = { error("Checking a row must not switch nodes") },
                    onStart = {}, onStop = {}, onTestLatency = {}
                )
            }
        }
        settle()
        click(tag("xray-manage"))
    }

    private fun Ui.openHeader(fixture: ProxyFixture): View {
        screen = { fixture.Header() }
        settle()
        clickDescription(label(R.string.chat_more_actions))
        return popupViews().single()
    }

    private class DrawerFixture(count: Int) {
        val id = "drawer.sample"
        private val hash = "a".repeat(64)
        private val record = PluginRecord(id, "1.0.0", true, 1, archiveSha256 = hash, manifestSha256 = hash,
            installRevision = "drawer-revision", contentHash = hash, fileHashes = emptyMap(), trustHash = hash)
        private val manifest = PluginManifest(1, id, LocalizedText.single("Drawer sample"), SemVer(1, 0, 0), "Sample publisher",
            "https://example.invalid/repository", LocalizedText.single("Drawer fixture"), "MIT", "1.0.0")
        private val entries = (0 until count).map { index ->
            PluginUiEntry(id, "entry-$index", LocalizedText.single("Drawer entry $index"), PluginUiSlots.DRAWER_FOOTER, "settings", handler = "action.run")
        } + PluginUiEntry(id, "other-slot", LocalizedText.single("Other slot"), PluginUiSlots.SETTINGS_HELP, "settings", handler = "action.other")
        private val content = PluginContent(uiEntries = entries)
        val snapshot = MutableStateFlow(PluginSnapshot(plugins = listOf(InstalledPlugin(record, PluginStatus.ENABLED, manifest, content))))
        val capture = PluginCapture(record, manifest, content, File("/workspace/plugin"), {}, {})
        val manager = mockk<PluginManager>()
        val gateway = mockk<PluginHostGateway>()
        val actions = mockk<PluginActions>()
        val host: PluginSlotHost
        init {
            every { manager.snapshot } returns snapshot
            every { manager.capture(id) } returns capture
            coEvery { manager.ensureLoaded() } returns Unit
            host = PluginSlotHost(manager, gateway, actions)
        }

        @Composable fun Drawer() {
            val browse = remember { MutableStateFlow<FileBrowseState>(FileBrowseState.Loading) }
            CompositionLocalProvider(LocalPluginSlotHost provides host) {
                ChatDrawerContent(
                    sessions = emptyList(), currentSessionId = null, agentStates = emptyMap(),
                    onSelect = {}, onDelete = {}, onRename = { _, _ -> }, onTogglePin = {}, onExport = {},
                    browseStateFlow = browse, sidebarVisible = true, expandedPaths = emptySet(),
                    onToggleExpand = {}, onOpenFile = {}, onRefreshBrowse = {},
                    onCreateFile = { _, _ -> }, onCreateFolder = { _, _ -> }, onRenameEntry = { _, _ -> },
                    onDeleteEntry = {}, onCopyEntry = { _, _ -> }, onCutEntry = { _, _ -> },
                    onPasteEntry = { _, _ -> }, onPasteOverwrite = {}, onCancelPasteOverwrite = {}, onClearClipboard = {},
                    onAddLocalFolder = {}, onRemoveLocalFolder = {}, onUploadFiles = {}, onUploadDirectory = {}, onCancelTransfer = {},
                    onNavigateToSettings = {}, searchQuery = "", searchState = ChatSearchState(),
                    onSearchQueryChange = {}, onClearSearch = {}, onOpenSearchHit = {}
                )
            }
        }
    }

    private class SlotFixture {
        private val id = "spacing.sample"
        private val hash = "a".repeat(64)
        private val entry = PluginUiEntry(id, "action", LocalizedText.single("Slot action"), PluginUiSlots.CHAT_HEADER_MENU, "settings", handler = "action.run")
        private val record = PluginRecord(id, "1.0.0", true, 1, archiveSha256 = hash, manifestSha256 = hash,
            installRevision = "spacing-revision", contentHash = hash, fileHashes = emptyMap(), trustHash = hash)
        private val manifest = PluginManifest(1, id, LocalizedText.single("Spacing sample"), SemVer(1, 0, 0), "Sample publisher",
            "https://example.invalid/repository", LocalizedText.single("Menu spacing fixture"), "MIT", "1.0.0")
        private val content = PluginContent(uiEntries = listOf(entry))
        val snapshot = MutableStateFlow(PluginSnapshot(plugins = listOf(InstalledPlugin(record, PluginStatus.ENABLED, manifest, content))))
        val capture = PluginCapture(record, manifest, content, File("/workspace/plugin"), {}, {})
        val manager = mockk<PluginManager>()
        val gateway = mockk<PluginHostGateway>()
        val actions = mockk<PluginActions>()
        val host: PluginSlotHost
        init {
            every { manager.snapshot } returns snapshot
            every { manager.capture(id) } returns capture
            coEvery { manager.ensureLoaded() } returns Unit
            host = PluginSlotHost(manager, gateway, actions)
        }
    }

    private class Ui(val activity: ComponentActivity, val view: ComposeView, val pump: (Int) -> Unit) {
        var screen by mutableStateOf<@Composable () -> Unit>({})
        fun nodes(merged: Boolean = false): Collection<SemanticsNode> {
            val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing }?.window?.decorView
            val views = if (dialog != null) listOf(dialog) else listOf(view) + popupViews()
            return views.mapNotNull(::findRoot).distinct().flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged) }
        }
        fun label(resource: Int, vararg args: Any) = activity.getString(resource, *args)
        fun speedEntry() = label(R.string.speed_tier_menu_entry, label(R.string.speed_tier_standard))
        fun tag(value: String, merged: Boolean = false) = nodes(merged).single { it.config.getOrNull(SemanticsProperties.TestTag) == value }
        fun hasText(value: String) = nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
        fun text(value: String) = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
        fun clickDescription(value: String) = click(nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true })
        fun clickText(value: String) = click(text(value))
        fun clickable(node: SemanticsNode): SemanticsNode {
            var target: SemanticsNode? = node
            while (target != null && target.config.getOrNull(SemanticsActions.OnClick)?.action == null) target = target.parent
            return requireNotNull(target)
        }
        fun click(node: SemanticsNode) {
            val target = clickable(node)
            assertFalse(target.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(target.config[SemanticsActions.OnClick].action).invoke())
            settle()
        }
        fun tryDisabledClick(id: String) {
            val node = tag(id)
            assertTrue(id, node.config.contains(SemanticsProperties.Disabled))
            node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        }
        fun assertSingleLineEllipsis(value: String) {
            val node = text(value)
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(requireNotNull(node.config[SemanticsActions.GetTextLayoutResult].action).invoke(layouts))
            val layout = layouts.single()
            assertEquals(1, layout.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, layout.layoutInput.overflow)
            assertTrue(node.size.width > 0 && layout.multiParagraph.intrinsics.maxIntrinsicWidth > node.size.width)
        }
        fun assertMainMenuRows() {
            val labels = listOf(label(R.string.chat_new_session), label(R.string.chat_open_git), label(R.string.chat_open_terminal),
                label(R.string.plugin_project_tools), speedEntry(), label(R.string.speed_tier_open_mcp))
            val rows = labels.map { clickable(text(it)) }
            assertEquals(6, rows.distinctBy { it.id }.size)
            assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "session-workflow-selector" })
            rows.forEach { assertEquals(48, it.size.height) }
            rows.zipWithNext().forEach { (before, after) -> assertEquals(before.bounds().bottom, after.bounds().top, 0.5f) }
        }
        fun settle() {
            var previous: List<String>? = null
            var stable = 0
            repeat(100) { frame ->
                pump(1)
                val geometry = nodes().map { "${it.id}:${it.positionInRoot}:${it.size}" }
                stable = if (geometry == previous) stable + 1 else 0
                if (stable >= 4 && frame >= 24) return
                previous = geometry
            }
            error("Plugin menu layout did not settle")
        }
    }

    private fun render(
        width: Int = 400,
        height: Int = 900,
        fontScale: Float = 1f,
        inspect: Ui.() -> Unit
    ): Unit = runTest(timeout = 20.seconds) {
        val previousFontScale = RuntimeEnvironment.getFontScale()
        if (fontScale != previousFontScale) RuntimeEnvironment.setFontScale(fontScale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) { recomposer.runRecomposeAndApplyChanges() }
        val previousInspector = isDebugInspectorInfoEnabled
        isDebugInspectorInfoEnabled = true
        var frame = 0L
        fun layout(window: View, exact: Boolean) {
            val mode = if (exact) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST
            window.measure(View.MeasureSpec.makeMeasureSpec(width, mode), View.MeasureSpec.makeMeasureSpec(height, mode))
            window.layout(0, 0, window.measuredWidth, window.measuredHeight)
            findRoot(window)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view) { count -> repeat(count) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            layout(view, true)
            popupViews().forEach { layout(it, false) }
            ShadowDialog.getShownDialogs().lastOrNull { it.isShowing }?.window?.decorView?.let { layout(it, true) }
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
        } }
        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    AIEditorTheme { ui.screen() }
                }
            }
            activity.setContentView(view)
            ui.pump(12)
            ui.inspect()
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
            if (fontScale != previousFontScale) RuntimeEnvironment.setFontScale(previousFontScale)
            isDebugInspectorInfoEnabled = previousInspector
        }
    }

    companion object {
        private fun SemanticsNode.texts(): List<String> =
            config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + children.flatMap { it.texts() }
        private fun SemanticsNode.bounds() = Rect(positionInRoot.x, positionInRoot.y, positionInRoot.x + size.width, positionInRoot.y + size.height)
        @Suppress("UNCHECKED_CAST")
        private fun popupViews(): List<View> {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val manager = type.getMethod("getInstance").invoke(null)
            val views = type.getDeclaredField("mViews").apply { isAccessible = true }.get(manager) as List<View>
            return views.filter { it.javaClass.name.contains("PopupLayout") }
        }
        private fun assertPopupRadius(popup: View, radius: Float) {
            val root = requireNotNull(findRoot(popup)).semanticsOwner.rootSemanticsNode
            fun layouts(info: LayoutInfo): List<LayoutInfo> {
                @Suppress("UNCHECKED_CAST")
                val children = info.javaClass.getMethod("getChildrenInfo").invoke(info) as List<LayoutInfo>
                return listOf(info) + children.flatMap(::layouts)
            }
            val shapes = layouts(root.layoutInfo).flatMap { info -> info.getModifierInfo().flatMap { modifier ->
                (modifier.modifier as? InspectableValue)?.inspectableElements?.mapNotNull { it.value as? Shape }?.toList().orEmpty()
            } }
            assertTrue("Popup has no production rounded $radius dp surface; shapes=$shapes", shapes.any {
                val outline = it.createOutline(Size(400f, 600f), LayoutDirection.Ltr, Density(1f))
                outline is Outline.Rounded && listOf(outline.roundRect.topLeftCornerRadius, outline.roundRect.topRightCornerRadius,
                    outline.roundRect.bottomLeftCornerRadius, outline.roundRect.bottomRightCornerRadius)
                    .all { corner -> abs(corner.x - radius) <= 0.5f && abs(corner.y - radius) <= 0.5f }
            })
        }
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
    }
}
