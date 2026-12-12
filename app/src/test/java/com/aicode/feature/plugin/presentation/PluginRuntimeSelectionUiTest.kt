package com.aicode.feature.plugin.presentation

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.container.BackendCapabilities
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import com.aicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.aicode.feature.agent.domain.workflow.WorkflowDescriptor
import com.aicode.feature.agent.presentation.component.ChatHeader
import com.aicode.feature.agent.presentation.component.SessionWorkflowMenuState
import com.aicode.feature.agent.presentation.runtime.ExecutionBackendSwitchCoordinator
import com.aicode.feature.plugin.domain.session.PluginSessionSummary
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.presentation.component.ExecutionBackendSelector
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w400dp-h900dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class PluginRuntimeSelectionUiTest {
    @Test fun menuDoesNotRenderUnsupportedOperations() = render {
        val session = session()
        screen = { PluginSessionMenu(session, setOf("rename"), false, { error("delete") }, { _, _ -> }, { error("pin") }) }
        pump(12)
        clickTag("external-session-manage-${session.id}")
        assertTrue(hasText(text(R.string.plugin_session_rename)))
        assertFalse(hasText(text(R.string.common_delete)))
        assertFalse(hasText(text(R.string.plugin_session_pin)))
    }

    @Test fun noManagementCapabilitiesMeansNoMenuButton() = render {
        screen = { PluginSessionMenu(session(), emptySet(), false, {}, { _, _ -> }, {}) }
        pump(12)
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("external-session-manage-") == true })
    }

    @Test fun missingWorkflowRemainsVisibleAndNeverFallsBackUntilAnExplicitChoice() = render {
        val chosen = mutableListOf<String>()
        val builtin = WorkflowDescriptor(AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID, "Agent")
        openSessionMenu(
            SessionWorkflowMenuState("test.removed:workflow", listOf(builtin), associated = true, busy = false, problem = null),
            onSelect = { chosen += it }
        )
        assertTrue(hasText(text(R.string.chat_workflow_label, text(R.string.chat_workflow_missing, "test.removed:workflow"))))
        assertTrue(hasText(text(R.string.chat_workflow_unavailable)))
        assertTrue(chosen.isEmpty())
        clickTag("session-workflow-selector")
        assertTrue(chosen.isEmpty())
        clickTag("session-workflow-${builtin.id}")
        assertEquals(listOf(builtin.id), chosen)
    }

    @Test fun unassociatedLegacySessionOffersConfirmationEntryWithoutChangingWorkflow() = render {
        var associations = 0
        val chosen = mutableListOf<String>()
        val builtin = WorkflowDescriptor(AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID, "Agent")
        openSessionMenu(
            SessionWorkflowMenuState(null, listOf(builtin), associated = false, busy = false, problem = null),
            onSelect = { chosen += it }, onAssociate = { associations++ }
        )
        assertTrue(hasText(text(R.string.chat_legacy_unassociated)))
        assertTrue(tag("session-workflow-selector").config.contains(SemanticsProperties.Disabled))
        assertEquals(0, associations)
        clickText(text(R.string.chat_legacy_associate))
        assertEquals(1, associations)
        assertTrue(chosen.isEmpty())
    }

    @Test fun invalidIdentityCannotBeReassociated() = render {
        openSessionMenu(
            SessionWorkflowMenuState(null, emptyList(), associated = false, busy = false, problem = null, invalidIdentity = true)
        )
        assertTrue(hasText(text(R.string.chat_workspace_identity_invalid)))
        assertFalse(hasText(text(R.string.chat_legacy_associate)))
        assertTrue(tag("session-workflow-selector").config.contains(SemanticsProperties.Disabled))
    }

    @Test fun busyAssociatedSessionShowsItsWorkflowButDisablesSelection() = render {
        val builtin = WorkflowDescriptor(AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID, "Agent")
        openSessionMenu(
            SessionWorkflowMenuState(null, listOf(builtin), associated = true, busy = true, problem = R.string.chat_workflow_change_failed)
        )
        assertTrue(hasText(text(R.string.chat_workflow_label, text(R.string.chat_workflow_builtin))))
        assertTrue(hasText(text(R.string.chat_workflow_change_failed)))
        assertTrue(tag("session-workflow-selector").config.contains(SemanticsProperties.Disabled))
        assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "session-workflow-${builtin.id}" })
    }

    @Test fun backendSelectionWaitsForConfirmationAndSourceRevisionInvalidatesIt() = render {
        val native = backend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, "Local")
        val plugin = backend("test.sample:backend", "Plugin")
        val registry = ExecutionBackendRegistry()
        registry.publish(native, Any()) {}
        registry.publish(plugin, Any()) {}
        registry.setActiveBackend(native.id)
        val selected = showBackends(registry)
        clickTag("execution-backend-selector")
        clickTag("execution-backend-${plugin.id}")
        assertTrue(selected.isEmpty())
        assertTrue(hasText(text(R.string.execution_backend_switch_confirm, "Plugin")))
        registry.setActiveBackend(plugin.id)
        registry.setActiveBackend(native.id)
        pump(12)
        assertTrue(hasText(text(R.string.execution_backend_changed)))
        assertTrue(button(text(R.string.common_switch)).config.contains(SemanticsProperties.Disabled))
        clickText(text(R.string.common_cancel))
        assertTrue(selected.isEmpty())
    }

    @Test fun sameUnselectedObjectRepublishedRequiresNewSelectionAndConfirmation() = render {
        val registry = ExecutionBackendRegistry()
        val native = registry.publish(backend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID, "Local"), Any()) {}
        val plugin = backend("test.sample:backend", "Plugin")
        val first = registry.publish(plugin, Any()) {}
        registry.setActiveBackend(native.backend.id)
        val source = registry.captureSelection()
        val selected = showBackends(registry)
        clickTag("execution-backend-selector")
        clickTag("execution-backend-${plugin.id}")
        assertTrue(hasText(text(R.string.execution_backend_switch_confirm, "Plugin")))
        val fresh = registry.publish(plugin, first.owner) {}
        pump(12)
        assertEquals(source, registry.captureSelection())
        assertTrue(hasText(text(R.string.execution_backend_changed)))
        assertTrue(button(text(R.string.common_switch)).config.contains(SemanticsProperties.Disabled))
        clickText(text(R.string.common_cancel))
        assertTrue(selected.isEmpty())
        clickTag("execution-backend-selector")
        clickTag("execution-backend-${plugin.id}")
        clickText(text(R.string.common_switch))
        assertSame(fresh, selected.single().target)
        assertEquals(source, selected.single().source)
    }

    @Test fun pluginRemoteEnvironmentNeverClaimsItsScriptRunsOnSsh() = render {
        val registry = ExecutionBackendRegistry()
        val plugin = registry.publish(backend("test.sample:backend", "Plugin"), Any()) {}
        registry.setActiveBackend(plugin.backend.id)
        showBackends(registry, ExecutionMode.REMOTE_SSH)
        assertTrue(hasText(text(R.string.execution_backend_plugin_remote)))
        assertTrue(hasText(text(R.string.execution_backend_runtime_local)))
    }

    private class Ui(val activity: ComponentActivity, val view: ComposeView, val pump: (Int) -> Unit) {
        var screen by mutableStateOf<@Composable () -> Unit>({})
        fun showBackends(
            registry: ExecutionBackendRegistry,
            nativeMode: ExecutionMode = ExecutionMode.LOCAL_PROOT
        ): List<ExecutionBackendSwitchCoordinator.Request> {
            val selected = mutableListOf<ExecutionBackendSwitchCoordinator.Request>()
            val settings = mockk<ContainerSettingsRepository> {
                every { activeProfileSelectionRevisions } returns MutableStateFlow(0L)
                every { profileConfigurationRevisions } returns MutableStateFlow(0L)
            }
            val modes = ExecutionModeHolder().apply { setMode(nativeMode) }
            val coordinator = ExecutionBackendSwitchCoordinator(registry, mockk(), mockk(), modes, settings)
            screen = {
                val choices by coordinator.choices.collectAsState(ExecutionBackendSwitchCoordinator.Choices())
                ExecutionBackendSelector(choices, null) { selected += it }
            }
            pump(12)
            return selected
        }
        fun text(res: Int, vararg args: Any) = activity.getString(res, *args)
        fun nodes(): List<SemanticsNode> {
            val roots = mutableListOf<ViewRootForTest>()
            fun collect(view: View) {
                if (view is ViewRootForTest) roots += view
                else if (view is ViewGroup) repeat(view.childCount) { collect(view.getChildAt(it)) }
            }
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::collect)
            if (roots.isEmpty()) { collect(view); popupViews().forEach(::collect) }
            return roots.flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
        }
        fun hasText(value: String) = nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
        fun tag(value: String) = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == value }
        fun button(value: String) = nodes().single { it.config.contains(SemanticsActions.OnClick) && it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
        fun openSessionMenu(
            menu: SessionWorkflowMenuState,
            onSelect: (String) -> Unit = { error("Unexpected workflow selection: $it") },
            onAssociate: () -> Unit = { error("Unexpected association request") }
        ) {
            screen = {
                ChatHeader("Session", null, 0, 0, {}, {}, {}, {}, sessionId = "session",
                    workflowMenu = menu, onSelectWorkflow = onSelect, onAssociateLegacySession = onAssociate)
            }
            pump(12)
            val more = text(R.string.chat_more_actions)
            click(nodes().single { it.config.contains(SemanticsActions.OnClick) &&
                more in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() })
        }
        fun clickTag(value: String) { click(tag(value)) }
        fun clickText(value: String) { click(button(value)) }
        private fun click(node: SemanticsNode) {
            assertFalse(node.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(node.config[SemanticsActions.OnClick].action).invoke())
            pump(12)
        }
    }

    private fun render(inspect: Ui.() -> Unit) = runTest(timeout = 20.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) { recomposer.runRecomposeAndApplyChanges() }
        var frame = 0L
        fun layout(window: View, exact: Boolean = true) {
            val mode = if (exact) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST
            window.measure(View.MeasureSpec.makeMeasureSpec(400, mode), View.MeasureSpec.makeMeasureSpec(900, mode))
            window.layout(0, 0, window.measuredWidth, window.measuredHeight)
            fun measure(view: View) {
                if (view is ViewRootForTest) view.measureAndLayoutForTest()
                else if (view is ViewGroup) repeat(view.childCount) { measure(view.getChildAt(it)) }
            }
            measure(window)
        }
        val ui = Ui(activity, view) { count -> repeat(count) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications(); runCurrent()
            layout(view)
            popupViews().forEach { layout(it, false) }
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let { layout(it) }
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
        } }
        try {
            view.setParentCompositionContext(recomposer)
            view.setContent { AIEditorTheme { ui.screen() } }
            activity.setContentView(view)
            ui.pump(12)
            ui.inspect()
        } finally {
            view.disposeComposition(); recomposer.cancel(); runner.cancel(); runCurrent()
            controller.pause().stop().destroy()
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        private fun popupViews(): List<View> {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val manager = type.getMethod("getInstance").invoke(null)
            val views = type.getDeclaredField("mViews").apply { isAccessible = true }.get(manager) as List<View>
            return views.filter { it.javaClass.name.contains("PopupLayout") }
        }
    }

    private fun backend(id: String, name: String): ExecutionBackend = mockk {
        every { this@mockk.id } returns id
        every { instanceId } returns when (id) {
            ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID -> WorkspaceRef.nativeLocal("local", "/").backendInstanceId
            else -> WorkspaceRef.pluginBackendId(id.substringBefore(':'), id.substringAfter(':'))
        }
        every { displayName } returns name
        every { capabilities } returns BackendCapabilities(isRemoteEnvironment = true)
    }

    private fun session() = PluginSessionSummary("test.sample:source|one", "one", "test.sample:source", "Source", "test.sample", "Sample", "1.0.0", "Session", "idle", false, 1, "Group", "", "")
}
