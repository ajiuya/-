package com.aicode.feature.terminal.presentation.component

import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.feature.agent.domain.container.ContainerInitState
import com.aicode.feature.agent.domain.container.runtime.MobileBuildRecovery
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.terminal.data.repository.TerminalSettings
import com.aicode.feature.terminal.domain.RunState
import com.aicode.feature.terminal.domain.TerminalTab
import com.aicode.feature.terminal.domain.model.TerminalThemePreset
import com.aicode.feature.terminal.presentation.TerminalHistoryUiState
import com.aicode.feature.terminal.presentation.TerminalViewModel
import com.termux.terminal.TerminalBuffer
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalFontResizeTest
import com.termux.view.TerminalView
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.Runs
import io.mockk.unmockkObject
import io.mockk.verify
import java.time.Duration
import java.util.IdentityHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE,
    shadows = [TerminalFontResizeTest.SizedPaintShadow::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class TerminalSurfaceFocusTest {
    @Test
    fun focusAndInputRestartWaitForAttachmentAndRunOnlyOnce(): Unit = withViews {
        val view = createView(original)
        val focus = TerminalSurfaceFocus(original, selection.viewModel)
        focus.post(view)
        val request = view.posted.single()
        focus.post(view)
        idle()
        assertFalse(view.isAttachedToWindow)
        assertEquals(0, view.focusRequests)
        verify(exactly = 0) { input.restartInput(any()) }

        mount(view)
        assertTrue(view.isAttachedToWindow)
        assertEquals(0, view.focusRequests)
        idle()
        assertEquals(1, view.focusRequests)
        assertTrue(view.hasFocus())
        verify(exactly = 1) { input.restartInput(view) }
        verify(exactly = 0) { input.showSoftInput(any(), any<Int>()) }
        request.run()
        idle()
        assertEquals(1, view.focusRequests)
        verify(exactly = 1) { input.restartInput(any()) }
        focus.release()
    }

    @Test
    fun queuedViewCannotFocusAfterActiveTabChangesBeforeComposition(): Unit = withViews {
        val oldView = createView(original)
        val oldFocus = TerminalSurfaceFocus(original, selection.viewModel)
        oldFocus.post(oldView)
        mount(oldView)
        val next = tab("term-B")
        selection.tabs.value = listOf(original, next)
        selection.activeId.value = next.id
        val nextView = createView(next)
        val nextFocus = TerminalSurfaceFocus(next, selection.viewModel)
        nextFocus.post(nextView)
        mount(nextView)
        idle()
        assertEquals(0, oldView.focusRequests)
        assertEquals(1, nextView.focusRequests)
        assertTrue(nextView.hasFocus())
        verify(exactly = 0) { input.restartInput(oldView) }
        verify(exactly = 1) { input.restartInput(nextView) }
        oldFocus.release()
        nextFocus.release()
    }

    @Test
    fun closedTabCannotFocusEvenIfItsIdIsStillActive(): Unit = withViews {
        val view = createView(original)
        val focus = TerminalSurfaceFocus(original, selection.viewModel)
        focus.post(view)
        mount(view)
        selection.tabs.value = emptyList()
        assertEquals(original.id, selection.activeId.value)
        idle()
        assertEquals(0, view.focusRequests)
        verify(exactly = 0) { input.restartInput(any()) }
        focus.release()
    }

    @Test
    fun modeGetterSwitchToSameIdRequiresOriginalTabIdentity(): Unit = withViews {
        val view = createView(original)
        val focus = TerminalSurfaceFocus(original, selection.viewModel)
        focus.post(view)
        mount(view)
        val previousTabs = selection.tabs
        val previousActiveId = selection.activeId
        val replacement = tab(original.id)
        selection.tabs = MutableStateFlow(listOf(replacement))
        selection.activeId = MutableStateFlow(replacement.id)
        assertSame(original, previousTabs.value.single())
        assertEquals(original.id, previousActiveId.value)
        idle()
        assertEquals(0, view.focusRequests)
        verify(exactly = 0) { input.restartInput(any()) }
        focus.release()
    }

    @Test
    fun supersededViewCannotFocusOrClearTheNewViewReference(): Unit = withViews {
        val oldView = createView(original)
        val oldFocus = TerminalSurfaceFocus(original, selection.viewModel)
        oldFocus.post(oldView)
        mount(oldView)
        val nextView = createView(original)
        val nextFocus = TerminalSurfaceFocus(original, selection.viewModel)
        nextFocus.post(nextView)
        mount(nextView)
        idle()
        assertEquals(0, oldView.focusRequests)
        assertEquals(1, nextView.focusRequests)
        verify(exactly = 0) { input.restartInput(oldView) }
        verify(exactly = 1) { input.restartInput(nextView) }
        oldFocus.release()
        assertSame(nextView, original.view)
        nextFocus.release()
        assertNull(original.view)
    }

    @Test
    fun detachedViewCannotRunThePendingFocusRequest(): Unit = withViews {
        val view = createView(original)
        val focus = TerminalSurfaceFocus(original, selection.viewModel)
        focus.post(view)
        mount(view)
        root.removeView(view)
        assertFalse(view.isAttachedToWindow)
        idle()
        assertEquals(0, view.focusRequests)
        verify(exactly = 0) { input.restartInput(any()) }
        focus.release()
    }

    @Test
    fun releaseInvalidatesBeforeRemovingTheSameRunnableAndClearingTheView(): Unit = withViews {
        val view = createView(original)
        val focus = TerminalSurfaceFocus(original, selection.viewModel)
        focus.post(view)
        val request = view.posted.single()
        mount(view)
        view.beforeRemove = { removed ->
            assertSame(request, removed)
            assertSame(view, original.view)
            removed.run()
            assertEquals(0, view.focusRequests)
            verify(exactly = 0) { input.restartInput(any()) }
        }
        focus.release()
        assertSame(request, view.removed.single())
        assertNull(original.view)
        idle()
        request.run()
        assertEquals(0, view.focusRequests)
        verify(exactly = 0) { input.restartInput(any()) }
        focus.release()
    }

    @Test
    fun releaseBeforeAttachmentRemovesTheViewQueueAndStaysInvalidOnAttachment(): Unit = withViews {
        val view = createView(original)
        val focus = TerminalSurfaceFocus(original, selection.viewModel)
        focus.post(view)
        val request = view.posted.single()
        focus.release()
        assertSame(request, view.removed.single())
        assertNull(original.view)
        mount(view)
        focus.post(view)
        idle()
        request.run()
        assertEquals(1, view.posted.size)
        assertEquals(0, view.focusRequests)
        verify(exactly = 0) { input.restartInput(any()) }
    }

    @Test(timeout = 90_000)
    fun surfaceMountRestartsInputOnceAndStyleRecompositionDoesNotRepeatIt(): Unit = render {
        val first = requireNotNull(original.view)
        assertTrue(first.isAttachedToWindow)
        verify(exactly = 0) { input.restartInput(any()) }
        pump()
        assertTrue(first.hasFocus())
        verify(exactly = 1) { input.restartInput(first) }
        settings = settings.copy(themeId = TerminalThemePreset.GITHUB_LIGHT.id, fontSizeSp = 18, cursorStyle = 2)
        pump()
        assertSame(first, original.view)
        assertSame(original.session, first.currentSession)
        assertEquals(TerminalThemePreset.GITHUB_LIGHT.background, (first.background as ColorDrawable).color)
        verify(exactly = 1) { input.restartInput(any()) }
        verify(exactly = 0) { input.showSoftInput(any(), any<Int>()) }
        verify(atLeast = 1) { original.session.updateSize(any(), any()) }
    }

    @Test(timeout = 90_000)
    fun fastComposeTabSwitchCancelsOldFocusAndOnlyRestartsTheNewInput(): Unit = render {
        val oldView = requireNotNull(original.view)
        val next = tab("term-B")
        selection.tabs.value = listOf(original, next)
        selection.activeId.value = next.id
        shownTab = next
        pump(drainPosted = false)
        val nextView = requireNotNull(next.view)
        assertNotSame(oldView, nextView)
        assertNull(original.view)
        pump()
        assertTrue(nextView.hasFocus())
        verify(exactly = 0) { input.restartInput(oldView) }
        verify(exactly = 1) { input.restartInput(nextView) }
    }

    @Test(timeout = 90_000)
    fun sameIdTabReplacementRecreatesTheViewAndCancelsTheOldCallback(): Unit = render {
        val oldView = requireNotNull(original.view)
        val replacement = tab(original.id)
        selection.tabs.value = listOf(replacement)
        shownTab = replacement
        pump(drainPosted = false)
        val replacementView = requireNotNull(replacement.view)
        assertNotSame(oldView, replacementView)
        assertSame(replacement.session, replacementView.currentSession)
        assertNull(original.view)
        pump()
        assertTrue(replacementView.hasFocus())
        verify(exactly = 0) { input.restartInput(oldView) }
        verify(exactly = 1) { input.restartInput(replacementView) }
    }

    @Test(timeout = 90_000)
    fun closingSurfaceBeforeItsPostedFocusClearsOwnershipAndDoesNotRestartInput(): Unit = render {
        val oldView = requireNotNull(original.view)
        selection.tabs.value = emptyList()
        selection.activeId.value = null
        shownTab = null
        pump(drainPosted = false)
        assertNull(original.view)
        pump()
        verify(exactly = 0) { input.restartInput(any()) }
        assertFalse(oldView.isAttachedToWindow)
    }

    @Test(timeout = 90_000)
    fun disposingPageCannotRestartInputOrClearAReopenedSurface(): Unit = render {
        val oldView = requireNotNull(original.view)
        (compose.parent as ViewGroup).removeView(compose)
        compose.disposeComposition()
        assertNull(original.view)
        val reopened = TerminalView(context, null)
        original.view = reopened
        idle()
        assertSame(reopened, original.view)
        verify(exactly = 0) { input.restartInput(any()) }
        assertFalse(oldView.isAttachedToWindow)
        original.view = null
    }

    @Test(timeout = 90_000)
    fun initialRecoveryIsDismissedOnPaneCloseAndDoesNotReappearWithTheSameViewModel(): Unit = render {
        val model = selection.viewModel
        val failure = TerminalViewModel.PrepareState.Error("Sync failed", MobileBuildRecovery())
        val state = MutableStateFlow<TerminalViewModel.PrepareState>(failure)
        every { model.prepareState } returns state
        every { model.containerInit } returns MutableStateFlow(ContainerInitState.Idle)
        every { model.revision } returns MutableStateFlow(0)
        every { model.creatingTab } returns MutableStateFlow(false)
        every { model.terminalStartupError } returns MutableStateFlow(null)
        every { model.terminalSettings } returns MutableStateFlow(TerminalSettings())
        every { model.executionMode } returns MutableStateFlow(ExecutionMode.LOCAL_PROOT)
        every { model.historyState } returns MutableStateFlow(TerminalHistoryUiState())
        selection.tabs.value = emptyList()
        selection.activeId.value = null
        shownTab = null
        every { model.onTerminalScreenClosed() } answers {
            state.compareAndSet(failure, TerminalViewModel.PrepareState.Ready)
            Unit
        }
        val label = context.getString(R.string.mobile_build_open_recovery)
        fun hasRecovery() = requireNotNull(findRoot(compose)).semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
            .any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true }
        showPreparation = true
        pump()
        assertTrue(hasRecovery())
        showPreparation = false
        pump()
        verify(exactly = 1) { model.onTerminalScreenClosed() }
        showPreparation = true
        pump()
        assertFalse(hasRecovery())
        verify(exactly = 0) { model.openMobileBuildRecovery(any()) }
        verify(exactly = 0) { model.prepare() }
    }

    @Test(timeout = 90_000)
    fun startupErrorStaysAboveImeAndClosingThePaneConsumesOnlyTheVisibleFailure(): Unit = render {
        val model = selection.viewModel
        val first = TerminalViewModel.StartupError("Sync failed", MobileBuildRecovery())
        val errors = MutableStateFlow<TerminalViewModel.StartupError?>(first)
        every { model.terminalStartupError } returns errors
        every { model.clearTerminalStartupError(any()) } answers { errors.compareAndSet(firstArg(), null); Unit }
        val label = context.getString(R.string.mobile_build_open_recovery)
        fun actions() = requireNotNull(findRoot(compose)).semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
            .filter { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true }
        showStartupHost = true
        repeat(6) { pump() }
        val action = actions().single().boundsInRoot
        assertTrue(action.height > 0f && action.top >= 0f && action.bottom <= 480f - 160f)
        showStartupHost = false
        pump()
        assertNull(errors.value)
        showStartupHost = true
        repeat(6) { pump() }
        assertTrue(actions().isEmpty())
        verify(exactly = 0) { model.openMobileBuildRecovery(any()) }
        val second = MobileBuildRecovery()
        errors.value = TerminalViewModel.StartupError(first.message, second)
        repeat(6) { pump() }
        assertTrue(requireNotNull(actions().single().config[SemanticsActions.OnClick].action).invoke())
        pump()
        verify(exactly = 1) { model.openMobileBuildRecovery(second) }
        assertNull(errors.value)
    }

    @Test(timeout = 90_000)
    fun realSurfaceKeepsTapKeyboardFallbackAndHardwareAndImeInputRouting(): Unit = render {
        pump()
        val terminal = requireNotNull(original.view)
        var inputs = 0
        original.onUserInput = { inputs++ }
        val time = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        val up = MotionEvent.obtain(time, time + 20, MotionEvent.ACTION_UP, 10f, 10f, 0)
        try {
            assertTrue(terminal.onTouchEvent(down))
            assertTrue(terminal.onTouchEvent(up))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout().toLong() + 1))
            pump()
            assertTrue(terminal.hasFocus())
            verify(exactly = 1) { input.showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT) }
            verify(exactly = 1) { input.restartInput(terminal) }
            assertEquals(0, inputs)
            val enter = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
            assertTrue(terminal.onKeyDown(enter.keyCode, enter))
            verify(exactly = 1) { original.session.write("\r") }
            assertEquals(1, inputs)
            val connection = requireNotNull(terminal.onCreateInputConnection(EditorInfo()))
            assertTrue(connection.commitText("x", 1))
            verify(exactly = 1) { original.session.writeCodePoint(false, 'x'.code) }
            assertEquals(2, inputs)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private class Selection(tab: TerminalTab) {
        var tabs = MutableStateFlow(listOf(tab))
        var activeId = MutableStateFlow<String?>(tab.id)
        val viewModel = mockk<TerminalViewModel>(relaxed = true)

        init {
            every { viewModel.tabs } answers { tabs }
            every { viewModel.activeTabId } answers { activeId }
            every { viewModel.modifiers } returns TerminalKeyModifiers()
        }
    }

    private class InputContext(activity: ComponentActivity, val input: InputMethodManager) : ContextThemeWrapper(activity, 0) {
        override fun getSystemService(name: String): Any? =
            if (name == Context.INPUT_METHOD_SERVICE) input else super.getSystemService(name)
    }

    private class ViewCalls {
        val posted = mutableListOf<Runnable>()
        val removed = mutableListOf<Runnable>()
        var beforeRemove: ((Runnable) -> Unit)? = null
        var focusRequests = 0
    }

    private class ViewUi(val root: FrameLayout, val context: InputContext) {
        val original = tab("term-A")
        val selection = Selection(original)
        val input get() = context.input
        private val observations = IdentityHashMap<TerminalView, ViewCalls>()
        val TerminalView.posted get() = observations.getValue(this).posted
        val TerminalView.removed get() = observations.getValue(this).removed
        val TerminalView.focusRequests get() = observations.getValue(this).focusRequests
        var TerminalView.beforeRemove: ((Runnable) -> Unit)?
            get() = observations.getValue(this).beforeRemove
            set(value) { observations.getValue(this).beforeRemove = value }

        fun createView(tab: TerminalTab): TerminalView {
            val view = TerminalView(context, null)
            val calls = ViewCalls()
            observations[view] = calls
            mockkObject(view)
            every { view.post(any()) } answers {
                calls.posted += firstArg<Runnable>()
                callOriginal()
            }
            every { view.removeCallbacks(any()) } answers {
                val action = firstArg<Runnable>()
                calls.beforeRemove?.invoke(action)
                calls.removed += action
                callOriginal()
            }
            every { view.requestFocus(any<Int>(), any<Rect>()) } answers {
                calls.focusRequests++
                callOriginal()
            }
            view.setTextSize(12)
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            view.setTerminalViewClient(AppTerminalViewClient(context, { view }, selection.viewModel.modifiers,
                { 12 }, {}, {}, {}))
            tab.view = view
            view.attachSession(tab.session)
            return view
        }

        fun stopObserving() {
            observations.keys.toList().forEach { unmockkObject(it) }
            observations.clear()
        }

        fun mount(view: TerminalView) {
            root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            root.addView(view)
            view.layout(0, 0, 320, 480)
            root.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    private fun withViews(inspect: ViewUi.() -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val root = FrameLayout(activity).apply { isFocusableInTouchMode = true }
        val ui = ViewUi(root, InputContext(activity, mockk(relaxed = true)))
        try {
            activity.setContentView(root)
            root.requestFocus()
            ui.inspect()
        } finally {
            ui.stopObserving()
            root.removeAllViews()
            controller.pause().stop().destroy()
        }
    }

    private class ComposeUi(
        val compose: ComposeView,
        val context: InputContext,
        val pumpFrames: (Boolean) -> Unit
    ) {
        val original = tab("term-A")
        val selection = Selection(original)
        val input get() = context.input
        var showPreparation by mutableStateOf(false)
        var showStartupHost by mutableStateOf(false)
        var shownTab by mutableStateOf<TerminalTab?>(original)
        var settings by mutableStateOf(TerminalSettings(fontPath = ""))
        fun pump(drainPosted: Boolean = true) = pumpFrames(drainPosted)
    }

    private fun render(inspect: ComposeUi.() -> Unit): Unit = runTest(timeout = 60.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val compose = ComposeView(activity)
        val context = InputContext(activity, mockk(relaxed = true))
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val colors = TerminalColors.COLOR_SCHEME.mDefaultColors.copyOf()
        var frame = 0L
        val ui = ComposeUi(compose, context) { drainPosted -> repeat(4) {
            if (drainPosted) idle()
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            compose.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY))
            compose.layout(0, 0, compose.measuredWidth, compose.measuredHeight)
            findRoot(compose)?.measureAndLayoutForTest()
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
        } }
        try {
            compose.setParentCompositionContext(recomposer)
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context) {
                    ui.shownTab?.let { tab ->
                        key(tab.id) {
                            TerminalSurface(tab, ui.selection.viewModel, ui.settings)
                        }
                    }
                    if (ui.showPreparation) {
                        TerminalScreen(ui.selection.viewModel, onNavigateBack = {}, embedded = true)
                    }
                    if (ui.showStartupHost) {
                        CompositionLocalProvider(LocalDensity provides Density(1f)) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                                TerminalStartupSnackbarHost(ui.selection.viewModel, bottomInset = 160.dp)
                            }
                        }
                    }
                }
            }
            activity.setContentView(compose)
            ui.pump(drainPosted = false)
            ui.inspect()
        } finally {
            compose.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
            colors.copyInto(TerminalColors.COLOR_SCHEME.mDefaultColors)
        }
    }

    companion object {
        private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))

        private fun tab(id: String): TerminalTab {
            val emulator = mockk<TerminalEmulator>(relaxed = true)
            emulator.mColumns = 80
            emulator.mRows = 24
            val colors = TerminalColors()
            TerminalEmulator::class.java.getDeclaredField("mColors").apply { isAccessible = true }
                .set(emulator, colors)
            assertSame(colors, emulator.mColors)
            var screen = TerminalBuffer(80, 100, 24)
            every { emulator.screen } answers { screen }
            val session = mockk<TerminalSession>(relaxed = true)
            every { session.emulator } returns emulator
            every { session.updateSize(any(), any()) } answers {
                emulator.mColumns = firstArg()
                emulator.mRows = secondArg()
                screen = TerminalBuffer(emulator.mColumns, maxOf(100, emulator.mRows), emulator.mRows)
            }
            every { emulator.setCursorStyle() } just Runs
            return TerminalTab(id, id, session, false, null, runState = RunState.Running)
        }

        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
    }
}
