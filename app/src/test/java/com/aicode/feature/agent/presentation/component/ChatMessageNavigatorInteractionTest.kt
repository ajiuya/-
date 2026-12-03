package com.aicode.feature.agent.presentation.component

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.presentation.ChatNavigationMarker
import java.time.Duration
import kotlin.math.cos
import kotlin.math.sin
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w400dp-h400dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class ChatMessageNavigatorInteractionTest {
    @Test
    fun navigatorAppearsAtExactlyThreeTurnsAndDisappearsBelowTheThreshold() = render(count = 2) {
        assertTrue(navigators().isEmpty())
        markers = testMarkers(3)
        frames(4)
        assertEquals(1, navigators().size)
        assertEquals(0f..2f, range().range)
        markers = testMarkers(2)
        frames(4)
        assertTrue(navigators().isEmpty())
    }

    @Test
    fun shortTickSeeksTheSpecificVisibleTurnOnlyAfterUpAndOnlyOnce() = render {
        val target = stripPosition(8)
        touch(MotionEvent.ACTION_DOWN, target)
        frames(2)
        assertTrue(seeks.isEmpty())
        touch(MotionEvent.ACTION_UP, target)
        frames(4)
        assertEquals(listOf("turn-8"), seekIds())
        assertFalse(previewOpen())
        frames(8)
        assertEquals(1, seeks.size)
    }

    @Test
    fun cancellingAShortPressNeverBecomesATap() = render {
        val target = stripPosition(8)
        touch(MotionEvent.ACTION_DOWN, target)
        touch(MotionEvent.ACTION_CANCEL, target)
        frames(4)
        assertTrue(seeks.isEmpty())
        assertFalse(previewOpen())
    }

    @Test
    fun longPressPreviewsWithoutSeekingAndReleaseSeeksOnce() = render {
        holdCurrent()
        assertTrue(previewOpen())
        assertTrue(seeks.isEmpty())
        val position = wheelPosition(2)
        touch(MotionEvent.ACTION_MOVE, position)
        frames(3)
        assertEquals(2f, range().current, 0f)
        assertTrue(texts().contains("Preview 2"))
        assertTrue(seeks.isEmpty())
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertEquals(listOf("turn-2"), seekIds())
        assertFalse(previewOpen())
        frames(8)
        assertEquals(1, seeks.size)
    }

    @Test
    fun releaseWithoutMovingAndReturningToTheHubKeepTheCurrentTurn() = render {
        holdCurrent()
        touch(MotionEvent.ACTION_UP, stripPosition(current))
        frames(4)
        assertTrue(seeks.isEmpty())
        holdCurrent()
        touch(MotionEvent.ACTION_MOVE, wheelPosition(1))
        frames(2)
        assertEquals(1f, range().current, 0f)
        touch(MotionEvent.ACTION_MOVE, geometry().center - Offset(2f, 0f))
        touch(MotionEvent.ACTION_UP, geometry().center - Offset(2f, 0f))
        frames(4)
        assertTrue(seeks.isEmpty())
        assertFalse(previewOpen())
    }

    @Test
    fun longPressCancelClosesThePreviewAndCannotCommit() = render {
        holdCurrent()
        val position = wheelPosition(1)
        touch(MotionEvent.ACTION_MOVE, position)
        frames(2)
        assertTrue(previewOpen())
        touch(MotionEvent.ACTION_CANCEL, position)
        frames(4)
        assertTrue(seeks.isEmpty())
        assertFalse(previewOpen())
    }

    @Test
    fun leavingTheBodyCancelsEvenWhenThePointerReturnsBeforeUp() = render {
        holdCurrent()
        touch(MotionEvent.ACTION_MOVE, Offset(-1f, 50f))
        frames(2)
        assertFalse(previewOpen())
        val position = wheelPosition(1)
        touch(MotionEvent.ACTION_MOVE, position)
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun secondPointerCancelsAnOpenWheelWithoutTransferringOwnership() = render {
        holdCurrent()
        val position = wheelPosition(1)
        touch(MotionEvent.ACTION_MOVE, position)
        touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), position, Offset(50f, 50f))
        frames(2)
        assertFalse(previewOpen())
        touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), position, Offset(50f, 50f))
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun secondPointerDuringTheHoldCannotProduceATapOrALongPress() = render {
        val position = stripPosition(current)
        touch(MotionEvent.ACTION_DOWN, position)
        touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), position, Offset(50f, 50f))
        frames(40)
        touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), position, Offset(50f, 50f))
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertFalse(previewOpen())
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun prependReorderAndCallbackReplacementKeepTheGestureSnapshotId() = render {
        val oldCallback = mutableListOf<ChatNavigationMarker>()
        callback = { oldCallback += it }
        frames(3)
        holdCurrent()
        val position = wheelPosition(2)
        touch(MotionEvent.ACTION_MOVE, position)
        frames(3)
        assertEquals(2f, range().current, 0f)
        val selected = markers[2].copy(timestamp = 321_000L, preview = "Fresh preview")
        val original = markers
        markers = listOf(ChatNavigationMarker("new", 0L, "new"), selected) +
            original.filterNot { it.messageId == selected.messageId }
        current = markers.indexOfFirst { it.messageId == "turn-10" }
        callback = { seeks += it }
        frames(4)
        assertTrue(previewOpen())
        assertTrue(texts().contains("Fresh preview"))
        assertEquals(1f, range().current, 0f)
        touch(MotionEvent.ACTION_MOVE, position)
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertTrue(oldCallback.isEmpty())
        assertEquals(listOf(selected), seeks)
    }

    @Test
    fun deletingTheSelectedIdClosesTheWheelAndUpDoesNotSeekItsReplacement() = render {
        holdCurrent()
        val position = wheelPosition(2)
        touch(MotionEvent.ACTION_MOVE, position)
        frames(3)
        markers = markers.filterNot { it.messageId == "turn-2" }
        frames(4)
        assertFalse(previewOpen())
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun shortTapAlsoKeepsItsDownIdAcrossReordering() = render {
        val position = stripPosition(8)
        touch(MotionEvent.ACTION_DOWN, position)
        markers = listOf(ChatNavigationMarker("new", 0, "new")) + markers
        current++
        frames(3)
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertEquals(listOf("turn-8"), seekIds())
    }

    @Test
    fun preLongPressDragReachesTheSiblingListWithoutSeeking() = render {
        val position = stripPosition(current)
        touch(MotionEvent.ACTION_DOWN, position)
        repeat(7) { step ->
            touch(MotionEvent.ACTION_MOVE, position - Offset(0f, (step + 1) * 12f))
            frames(2)
        }
        touch(MotionEvent.ACTION_UP, position - Offset(0f, 84f))
        frames(4)
        assertTrue(listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0)
        assertFalse(previewOpen())
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun rangeSemanticsAndCustomActionsOfferExactSelectionWithoutLongPress() = render {
        val info = range()
        assertEquals(10f, info.current, 0f)
        assertEquals(0f..19f, info.range)
        assertEquals(18, info.steps)
        val setProgress = requireNotNull(navigator().config.getOrNull(SemanticsActions.SetProgress)?.action)
        assertTrue(setProgress(2f))
        frames(3)
        assertEquals(listOf("turn-2"), seekIds())
        assertFalse(previewOpen())
        val actions = requireNotNull(navigator().config.getOrNull(SemanticsActions.CustomActions))
        assertEquals(listOf(activity.getString(R.string.chat_navigator_previous), activity.getString(R.string.chat_navigator_next)),
            actions.map { it.label })
        assertTrue(actions[0].action())
        assertTrue(actions[1].action())
        assertEquals(listOf("turn-2", "turn-9", "turn-11"), seekIds())
        assertFalse(setProgress(Float.NaN))
        assertFalse(setProgress(10f))
    }

    @Test
    fun idleSemanticsClickSeeksTheLatestCurrentMarkerAndCallback() = render {
        val oldCallback = mutableListOf<ChatNavigationMarker>()
        callback = { oldCallback += it }
        frames(3)
        val initialClick = requireNotNull(navigator().config.getOrNull(SemanticsActions.OnClick))
        assertEquals(activity.getString(R.string.chat_navigator_seek, 11, 20), initialClick.label)
        val action = requireNotNull(initialClick.action)
        val latest = markers[12].copy(timestamp = 765_000L, preview = "Latest current preview")
        markers = markers.map { if (it.messageId == latest.messageId) latest else it }
        current = 12
        callback = { seeks += it }
        frames(4)
        assertEquals(activity.getString(R.string.chat_navigator_seek, 13, 20),
            navigator().config.getOrNull(SemanticsActions.OnClick)?.label)
        assertFalse(previewOpen())
        assertTrue(action())
        frames(4)
        assertTrue(oldCallback.isEmpty())
        assertEquals(listOf(latest), seeks)
        assertFalse(previewOpen())
        frames(4)
        assertEquals(1, seeks.size)
    }

    @Test
    fun previewSemanticsClickCommitsTheStableIdOnceBeforePointerUp() = render {
        val oldCallback = mutableListOf<ChatNavigationMarker>()
        callback = { oldCallback += it }
        frames(3)
        holdCurrent()
        val position = wheelPosition(2)
        touch(MotionEvent.ACTION_MOVE, position)
        frames(3)
        assertEquals(2f, range().current, 0f)
        val action = requireNotNull(navigator().config.getOrNull(SemanticsActions.OnClick)?.action)
        val selected = markers[2].copy(timestamp = 321_000L, preview = "Updated selected preview")
        markers = listOf(ChatNavigationMarker("new", 0, "new"), selected) +
            markers.filterNot { it.messageId == selected.messageId }
        current = markers.indexOfFirst { it.messageId == "turn-10" }
        callback = { seeks += it }
        frames(4)
        assertTrue(previewOpen())
        assertEquals(1f, range().current, 0f)
        assertEquals(activity.getString(R.string.chat_navigator_seek, 2, 21),
            navigator().config.getOrNull(SemanticsActions.OnClick)?.label)
        assertTrue(seeks.isEmpty())
        assertTrue(action())
        frames(4)
        assertTrue(oldCallback.isEmpty())
        assertEquals(listOf(selected), seeks)
        assertFalse(previewOpen())
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertEquals(listOf(selected), seeks)
        assertFalse(previewOpen())
    }

    @Test
    fun rtlStripKeepsPhysicalRightBoundsAndItsTapTarget() = render(layoutDirection = LayoutDirection.Rtl) {
        val strip = navigator().layoutBounds()
        assertEquals(Rect(376f, 118f, 400f, 202f), strip)
        val target = Offset(390f, 136f)
        touch(MotionEvent.ACTION_DOWN, target)
        frames(2)
        assertTrue(seeks.isEmpty())
        touch(MotionEvent.ACTION_UP, target)
        frames(4)
        assertEquals(listOf("turn-8"), seekIds())
        assertFalse(previewOpen())
    }

    @Test
    fun rtlWheelAndPreviewStayWithinTheirPhysicalMeasuredBounds() = render(layoutDirection = LayoutDirection.Rtl) {
        holdCurrent()
        val wheel = nodes().single { node ->
            node.config.getOrNull(SemanticsProperties.TestTag) == "chat_navigator_wheel"
        }.layoutBounds()
        assertEquals(Rect(292f, 56f, 396f, 264f), wheel)
        val position = wheelPosition(2)
        touch(MotionEvent.ACTION_MOVE, position)
        frames(3)
        val preview = nodes().single { it.config.contains(SemanticsProperties.PaneTitle) }.layoutBounds()
        val expected = geometry().previewAt(2, 20)
        assertEquals(80f, preview.left, 0f)
        assertEquals(284f, preview.right, 0f)
        assertEquals(expected.top, preview.top, 1f)
        assertEquals(expected.bottom, preview.bottom, 1f)
        assertTrue(preview.left >= 0f && preview.top >= 0f && preview.right < wheel.left && preview.bottom <= heightPx)
        assertEquals(2f, range().current, 0f)
        assertTrue(seeks.isEmpty())
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertEquals(listOf("turn-2"), seekIds())
        assertFalse(previewOpen())
    }

    @Test
    fun activeFocusRetainsTheComposerUntilTheNavigatorIsExplicitlyFocused() = render {
        focus(composer())
        assertTrue(isFocused(composer()))
        holdCurrent()
        assertTrue(isFocused(composer()))
        activity.onBackPressedDispatcher.onBackPressed()
        frames(4)
        assertFalse(previewOpen())
        touch(MotionEvent.ACTION_UP, stripPosition(current))
        assertTrue(seeks.isEmpty())
        focus(navigator())
        assertTrue(isFocused(navigator()))
        key(KeyEvent.KEYCODE_DPAD_UP)
        frames(3)
        assertEquals(9f, range().current, 0f)
        assertTrue(seeks.isEmpty())
        key(KeyEvent.KEYCODE_ENTER)
        frames(3)
        assertEquals(listOf("turn-9"), seekIds())
        assertFalse(previewOpen())
    }

    @Test
    fun homeEndAndEscapePreviewPreciselyAndCancelWithoutSeeking() = render {
        focus(navigator())
        key(KeyEvent.KEYCODE_MOVE_HOME)
        frames(3)
        assertEquals(0f, range().current, 0f)
        key(KeyEvent.KEYCODE_MOVE_END)
        frames(3)
        assertEquals(19f, range().current, 0f)
        assertTrue(seeks.isEmpty())
        key(KeyEvent.KEYCODE_ESCAPE)
        frames(3)
        assertFalse(previewOpen())
        key(KeyEvent.KEYCODE_ENTER)
        frames(3)
        assertTrue(seeks.isEmpty())
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        frames(3)
        assertEquals(11f, range().current, 0f)
        key(KeyEvent.KEYCODE_ENTER)
        frames(3)
        assertEquals(listOf("turn-11"), seekIds())
    }

    @Test
    fun escapeFromTheComposerCancelsAPointerPreviewWithoutTakingFocus() = render {
        focus(composer())
        holdCurrent()
        val position = wheelPosition(2)
        touch(MotionEvent.ACTION_MOVE, position)
        frames(2)
        key(KeyEvent.KEYCODE_ESCAPE)
        frames(3)
        assertFalse(previewOpen())
        assertTrue(isFocused(composer()))
        touch(MotionEvent.ACTION_UP, position)
        frames(3)
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun removingTheNavigatorDuringAnActiveGestureCannotCommit() = render {
        holdCurrent()
        val position = wheelPosition(2)
        touch(MotionEvent.ACTION_MOVE, position)
        visible = false
        frames(4)
        assertTrue(navigators().isEmpty())
        touch(MotionEvent.ACTION_UP, position)
        frames(4)
        assertTrue(seeks.isEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowMeasuredBodyKeepsPreviewAndWheelInsideAndUnmovedReleaseDoesNotSeek() = render(widthPx = 80, heightPx = 96) {
        holdCurrent()
        assertTrue(previewOpen())
        val pane = nodes().single { it.config.contains(SemanticsProperties.PaneTitle) }
        val bounds = pane.layoutBounds()
        assertTrue(bounds.width > 0f && bounds.width < 124f)
        assertTrue(bounds.left >= 0f && bounds.top >= 0f && bounds.right <= widthPx && bounds.bottom <= heightPx)
        assertEquals(geometry().preview.width, bounds.width, 1f)
        assertEquals(geometry().preview.height, bounds.height, 1f)
        assertTrue(geometry().wheel.top >= bounds.bottom - 1f)
        touch(MotionEvent.ACTION_UP, stripPosition(current))
        frames(4)
        assertTrue(seeks.isEmpty())
        assertFalse(previewOpen())
    }

    @Test
    fun previewTreatsUnicodeAsPlainTextAndBoundsTheRenderedString() = render {
        val preview = "🙂 <b>plain</b> **text** e\u0301 " + "long ".repeat(80)
        markers = markers.map { if (it.messageId == "turn-2") it.copy(preview = preview) else it }
        frames(3)
        holdCurrent()
        touch(MotionEvent.ACTION_MOVE, wheelPosition(2))
        frames(3)
        assertTrue(texts().contains(preview.take(160)))
        assertFalse(texts().contains(preview))
        val description = requireNotNull(navigator().config.getOrNull(SemanticsProperties.StateDescription))
        assertTrue(description.contains(preview.take(160)))
        assertTrue(description.contains(formatClockTime(markers[2].timestamp)))
        assertTrue(seeks.isEmpty())
        touch(MotionEvent.ACTION_CANCEL, wheelPosition(2))
    }

    @Test
    fun disabledChatAnimationsDoNotLeaveThePreviewOrRequestAnimationFrames() = render {
        holdCurrent()
        assertTrue(previewOpen())
        touch(MotionEvent.ACTION_CANCEL, stripPosition(current))
        frames(4)
        assertFalse(previewOpen())
        assertFalse(awaitsFrames())
        assertTrue(seeks.isEmpty())
    }

    private class NavigatorUi(
        val activity: ComponentActivity,
        private val view: ComposeView,
        val widthPx: Int,
        val heightPx: Int,
        count: Int,
        private val frame: () -> Unit,
        val awaitsFrames: () -> Boolean,
    ) {
        var markers by mutableStateOf(testMarkers(count))
        var current by mutableIntStateOf(minOf(10, (count - 1).coerceAtLeast(0)))
        var visible by mutableStateOf(true)
        var callback by mutableStateOf<(ChatNavigationMarker) -> Unit>({ seeks += it })
        val seeks = mutableListOf<ChatNavigationMarker>()
        val listState = LazyListState()
        private var downTime = 0L

        fun nodes(): List<SemanticsNode> = root().semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        fun navigators() = nodes().filter { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
        fun navigator(): SemanticsNode = navigators().single()
        fun composer(): SemanticsNode = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "composer" }
        fun range() = requireNotNull(navigator().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo))
        fun previewOpen() = nodes().any { it.config.contains(SemanticsProperties.PaneTitle) }
        fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        fun frames(count: Int) = repeat(count) { frame() }
        fun seekIds() = seeks.map { it.messageId }
        fun geometry() = chatNavigatorGeometry(widthPx, heightPx, minOf(7, markers.size), 1f)
        fun stripPosition(index: Int): Offset {
            val window = chatNavigatorWindow(markers.size, current)
            val strip = geometry().strip
            return Offset(strip.right - 6f, strip.top + strip.height * (index - window.first + 0.5f) / window.count())
        }
        fun wheelPosition(index: Int, count: Int = markers.size): Offset {
            val geometry = geometry()
            val angle = wheelAngleRadians(index.toFloat(), count)
            return geometry.center + Offset(cos(angle), sin(angle)) * (geometry.radius * 0.8f)
        }
        fun holdCurrent() {
            touch(MotionEvent.ACTION_DOWN, stripPosition(current))
            frames(40)
            assertTrue("The controlled long press must open the preview", previewOpen())
        }
        fun focus(node: SemanticsNode) {
            assertTrue(requireNotNull(node.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            frames(4)
        }
        fun isFocused(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Focused) == true
        fun key(code: Int) {
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                val event = KeyEvent(action, code)
                if (!activity.dispatchKeyEvent(event)) {
                    ReflectionHelpers.callInstanceMethod<View?>(activity.window.decorView, "dispatchUnhandledKeyEvent",
                        ClassParameter.from(KeyEvent::class.java, event))
                }
            }
        }
        fun touch(action: Int, position: Offset, second: Offset? = null) {
            if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
            val positions = listOfNotNull(position, second)
            val properties = positions.indices.map { index ->
                MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER }
            }.toTypedArray()
            val coordinates = positions.map { point ->
                MotionEvent.PointerCoords().apply { x = point.x; y = point.y; pressure = 1f; size = 1f }
            }.toTypedArray()
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, positions.size, properties,
                coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { (root() as View).dispatchTouchEvent(event) } finally { event.recycle() }
        }
        fun root(): ViewRootForTest = requireNotNull(findRoot(view))
    }

    private fun render(
        count: Int = 20,
        widthPx: Int = 400,
        heightPx: Int = 320,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        inspect: suspend NavigatorUi.() -> Unit,
    ) = runTest(timeout = 15.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val looper = shadowOf(Looper.getMainLooper())
        var frame = 0L
        val ui = NavigatorUi(activity, view, widthPx, heightPx, count, frame = {
            looper.idleFor(Duration.ofMillis(16))
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
            Snapshot.sendApplyNotifications()
            view.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx + 48, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            findRoot(view)?.measureAndLayoutForTest()
        }, awaitsFrames = { clock.hasAwaiters })
        try {
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChatAnimationsEnabled provides false,
                    LocalLayoutDirection provides layoutDirection) {
                    AIEditorTheme(darkTheme = false) { NavigatorFixture(ui) }
                }
            }
            activity.setContentView(view, ViewGroup.LayoutParams(widthPx, heightPx + 48))
            ui.frames(6)
            assertNotNull(findRoot(view))
            ui.inspect()
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
        }
    }

    @Composable
    private fun NavigatorFixture(ui: NavigatorUi) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(ui.heightPx.dp)) {
                LazyColumn(Modifier.fillMaxSize(), state = ui.listState) {
                    items(100) { Spacer(Modifier.fillMaxWidth().height(40.dp)) }
                }
                if (ui.visible) ChatMessageNavigator(ui.markers, ui.current, ui.callback, Modifier.fillMaxSize())
            }
            Box(Modifier.size(48.dp).testTag("composer").focusable())
        }
    }

    companion object {
        private fun testMarkers(count: Int) = List(count) { index ->
            ChatNavigationMarker("turn-$index", index * 60_000L, "Preview $index")
        }
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { findRoot(view.getChildAt(it))?.let { root -> return root } }
            return null
        }
        private fun SemanticsNode.layoutBounds(): Rect =
            Rect(layoutInfo.coordinates.localToRoot(Offset.Zero), Size(layoutInfo.width.toFloat(), layoutInfo.height.toFloat()))
    }
}
