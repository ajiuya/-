package com.aicode.feature.agent.presentation.component

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h1000dp-mdpi", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class ToolPermissionPanelLayoutTest {
    @Test(timeout = 30_000)
    fun longSummaryDetailsAndMultilineNoteShareTheBodyWhileAllChoicesStayFixedAboveTheKeyboard() {
        val request = request()
        render(width = 320, height = 640, bottomReserve = 320, request = request) {
            assertFixedActions()
            assertAllLabelsFit()
            val noteText = requireNotNull(request.approvalNote)
            val note = textNode(noteText)
            assertCompleteText(note)
            assertTrue("Explicit note line breaks and natural wrapping must both be measured",
                note.textLayout().lineCount > noteText.count { it == '\n' } + 1)
            assertTrue(scrollMaximum(BODY) > 0f)
            val actionsBefore = tagged(ACTIONS).layoutBounds()
            val headerBefore = tagged(HEADER).layoutBounds()
            scrollToEnd(BODY)
            assertEquals(actionsBefore, tagged(ACTIONS).layoutBounds())
            assertEquals(headerBefore, tagged(HEADER).layoutBounds())
            assertLastLineVisible(requireNotNull(request.approvalNote), tagged(BODY).boundsInRoot)
            assertFixedActions()
            tapAllChoices()
        }
    }

    @Test(timeout = 30_000)
    fun shortContentKeepsItsNaturalHeightAndHeaderTouchStillCollapsesAndExpands() {
        render(request = request().copy(summary = "Review this command", details = "", approvalNote = null)) {
            assertFixedActions()
            assertTrue(tagged(BODY).layoutBounds().height < 160f)
            assertEquals(0f, scrollMaximum(BODY), 0f)
            assertAllLabelsFit()
            tap(tagged(HEADER).layoutBounds().center)
            awaitUi("Collapsed action footer") { taggedOrNull(ACTIONS) == null }
            assertInside(tagged(HEADER).layoutBounds(), available)
            tap(tagged(HEADER).layoutBounds().center)
            awaitUi("Expanded action footer") { taggedOrNull(ACTIONS) != null }
            settle()
            assertFixedActions()
            tapAllChoices()
        }
    }

    @Test(timeout = 30_000)
    fun englishSessionLabelWrapsCompletelyAtNarrowWidthAndFontScaleTwoAndEdgesRemainTouchable() {
        render(width = 280, height = 760, bottomReserve = 160, fontScale = 2f) {
            assertFixedActions()
            assertAllLabelsFit()
            val label = textNode(activity.getString(R.string.chat_perm_session_allow))
            assertTrue("The session label must use multiple measured lines", label.textLayout().lineCount >= 2)
            assertEquals(2f, label.textLayout().layoutInput.density.fontScale, 0f)
            tapAllChoices(atEdge = true)
        }
    }

    @Test(timeout = 30_000)
    @Config(qualifiers = "zh-rCN-w400dp-h1000dp-mdpi")
    fun chineseSmallScreenAtFontScaleOnePointSixKeepsFullSessionTextAndFixedActions() {
        val request = request(chinese = true)
        render(width = 280, height = 680, bottomReserve = 220, fontScale = 1.6f, request = request) {
            assertFixedActions()
            assertAllLabelsFit()
            assertEquals("本会话始终允许", activity.getString(R.string.chat_perm_session_allow))
            assertEquals(1.6f, textNode(activity.getString(R.string.chat_perm_session_allow))
                .textLayout().layoutInput.density.fontScale, 0f)
            val actionsBefore = tagged(ACTIONS).layoutBounds()
            scrollToEnd(BODY)
            assertEquals(actionsBefore, tagged(ACTIONS).layoutBounds())
            assertLastLineVisible(requireNotNull(request.approvalNote), tagged(BODY).boundsInRoot)
            tapAllChoices(atEdge = true)
        }
    }

    @Test(timeout = 30_000)
    fun inAppReviewOffersAllThreeChoicesWithABoundHostGrant() {
        val request = request().copy(reviewInApp = true,
            sessionGrant = ToolPermissionManager.HOST_WRITE_GRANT_PREFIX + "layout-source")
        assertTrue(request.canAllowSession)
        render(request = request) {
            assertFixedActions()
            assertAllLabelsFit()
            assertFalse(tagged(SESSION).config.contains(SemanticsProperties.Disabled))
            assertTrue(taggedOrNull("tool_permission_session_unavailable") == null)
            tapAllChoices()
        }
    }

    @Test(timeout = 30_000)
    fun inAppWriteFileReviewCanScrollPastTheSummaryToTheUntruncatedArgumentTail() {
        val path = "/system/review-fixture.txt"
        val tail = "END-OF-REVIEWED-CONTENT"
        val content = (1..24).joinToString(" ") { "File content section $it must be reviewed." } + " $tail"
        val args = """{"path":"$path","content":"$content"}"""
        val request = request().copy(toolName = "writeFile", summary = "Write to $path",
            details = "${content.length} characters; overwrite allowed", argsPreview = args, approvalNote = null,
            sessionGrant = ToolPermissionManager.HOST_WRITE_GRANT_PREFIX + "write-file-source", reviewInApp = true)
        assertFalse(tail in request.summary || tail in request.details)
        render(width = 320, height = 720, bottomReserve = 220, request = request) {
            val arguments = tagged("tool_permission_arguments")
            assertEquals(args, arguments.textLayout().layoutInput.text.text)
            assertCompleteText(arguments)
            assertTrue(arguments.layoutBounds().bottom > tagged(BODY).boundsInRoot.bottom)
            assertTrue(scrollMaximum(BODY) > 0f)
            val actionsBefore = tagged(ACTIONS).layoutBounds()
            scrollToEnd(BODY)
            assertTrue(scrollValue(BODY) > 0f)
            assertLastLineVisible(args, tagged(BODY).boundsInRoot)
            assertEquals(actionsBefore, tagged(ACTIONS).layoutBounds())
            assertFixedActions()
        }
    }

    @Test(timeout = 30_000)
    fun inAppReviewWithoutAGrantOnlyDispatchesRejectAndOnce() {
        assertDisabledSessionChoice(request().copy(reviewInApp = true, sessionGrant = null))
    }

    @Test(timeout = 30_000)
    fun inAppReviewWithAnIncompleteHostGrantKeepsTheSessionChoiceVisibleButDisabled() {
        assertDisabledSessionChoice(request().copy(reviewInApp = true,
            sessionGrant = ToolPermissionManager.HOST_WRITE_GRANT_PREFIX + "  "))
    }

    @Test(timeout = 30_000)
    fun missingSessionEligibilityKeepsTheDisabledChoiceAndReadableReasonWithoutGrantingOnTouch() {
        assertDisabledSessionChoice(request().copy(sessionGrant = null))
    }

    private fun assertDisabledSessionChoice(request: PendingToolPermission) {
        assertFalse(request.canAllowSession)
        render(width = 320, height = 720, bottomReserve = 220, request = request) {
            assertFixedActions()
            assertAllLabelsFit()
            assertTrue(tagged(SESSION).config.contains(SemanticsProperties.Disabled))
            val reason = textNode(activity.getString(R.string.permission_session_unavailable))
            assertCompleteText(reason, visible = true)
            assertInside(reason.layoutBounds(), available)
            tap(tagged(SESSION).layoutBounds().center)
            tap(edgeOf(tagged(SESSION).layoutBounds()))
            assertTrue("A disabled session action must never produce a callback", choices.isEmpty())
            tap(tagged(REJECT).layoutBounds().center)
            assertEquals(listOf(PermissionChoice.REJECT), choices)
            tap(tagged(ONCE).layoutBounds().center)
            assertEquals(listOf(PermissionChoice.REJECT, PermissionChoice.ONCE), choices)
        }
    }

    @Test(timeout = 30_000)
    fun extremelyShortKeyboardViewportScrollsTheWholePanelToEveryChoiceAndDispatchesRealTouches() {
        render(width = 280, height = 460, bottomReserve = 300, fontScale = 2f) {
            assertTrue("A short viewport must scroll the entire panel", scrollMaximum(PANEL_SCROLL) > 0f)
            assertInside(tagged(HEADER).layoutBounds(), available)
            assertAllLabelsFit(visible = false)
            for ((tag, choice) in choiceTags) {
                reveal(tag)
                val button = tagged(tag)
                assertInside(button.layoutBounds(), available)
                assertUnclipped(button)
                tap(if (choice == PermissionChoice.ONCE) edgeOf(button.layoutBounds()) else button.layoutBounds().center)
                assertEquals(choiceTags.take(choices.size).map { it.second }, choices)
                assertEquals(choice, choices.last())
            }
            assertEquals(listOf(PermissionChoice.REJECT, PermissionChoice.ONCE, PermissionChoice.ALWAYS_SESSION), choices)
            assertTrue(scrollValue(PANEL_SCROLL) > 0f)
        }
    }

    @Test(timeout = 30_000)
    @Config(qualifiers = "zh-rCN-w400dp-h1000dp-mdpi")
    fun veryShortViewportCanScrollToDisabledReasonAndSessionTouchStillDoesNothing() {
        render(width = 280, height = 480, bottomReserve = 300, fontScale = 1.6f,
            request = request(chinese = true).copy(sessionId = "")) {
            assertTrue(scrollMaximum(PANEL_SCROLL) > 0f)
            scrollToEnd(PANEL_SCROLL)
            val reason = textNode(activity.getString(R.string.permission_session_unavailable))
            assertCompleteText(reason, visible = true)
            assertInside(reason.layoutBounds(), available)
            reveal(SESSION)
            assertUnclipped(tagged(SESSION))
            tap(tagged(SESSION).layoutBounds().center)
            tap(edgeOf(tagged(SESSION).layoutBounds()))
            assertTrue(choices.isEmpty())
        }
    }

    private fun request(chinese: Boolean = false): PendingToolPermission = PendingToolPermission(
        id = "layout-request",
        toolName = "Bash",
        title = if (chinese) "确认执行工具" else "Review tool execution",
        summary = if (chinese) "请确认本次工具请求，核对来源、会话和实际操作范围。".repeat(3)
            else "Review the execution source, current session and exact operation before continuing. ".repeat(3),
        details = (1..4).joinToString("\n") { "command-$it --review-source --session-only" },
        argsPreview = "{}",
        approvalNote = if (chinese) {
            "仅对当前会话和执行来源生效，后续变更仍需要重新确认。".repeat(5) +
                "\n请阅读这段显式换行的授权说明，确认操作内容和本次会话。".repeat(2) + "授权说明结束"
        } else {
            "This approval is limited to the current conversation and verified execution source. ".repeat(4) +
                "\nThis note has an explicit line break and wraps naturally at narrow widths. ".repeat(2) + "End of approval note"
        },
        sessionGrant = "layout-session-grant",
        sessionId = "layout-session"
    )

    private fun SemanticsNode.layoutBounds(): Rect = Rect(
        positionInRoot, Size(size.width.toFloat(), size.height.toFloat())
    )

    private fun SemanticsNode.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        assertTrue(requireNotNull(config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action).invoke(results))
        return results.single()
    }

    private fun assertInside(bounds: Rect, container: Rect) {
        assertTrue("Nonzero bounds required: $bounds", bounds.width > 0f && bounds.height > 0f)
        assertTrue("Unclipped bounds $bounds must fit available rect $container",
            bounds.left >= container.left - 0.1f && bounds.right <= container.right + 0.1f &&
                bounds.top >= container.top - 0.1f && bounds.bottom <= container.bottom + 0.1f)
    }

    private fun assertUnclipped(node: SemanticsNode) {
        val natural = node.layoutBounds()
        val clipped = node.boundsInRoot
        val description = "tag=${node.config.getOrNull(SemanticsProperties.TestTag)}, natural=$natural, clipped=$clipped"
        assertEquals(description, natural.left, clipped.left, 0.1f)
        assertEquals(description, natural.top, clipped.top, 0.1f)
        assertEquals(description, natural.right, clipped.right, 0.1f)
        assertEquals(description, natural.bottom, clipped.bottom, 0.1f)
    }

    private fun assertCompleteText(node: SemanticsNode, visible: Boolean = false) {
        val layout = node.textLayout()
        val text = layout.layoutInput.text.text
        val natural = node.layoutBounds()
        val description = "text='$text', fontScale=${layout.layoutInput.density.fontScale}, " +
            "natural=$natural, layout=${layout.size}, paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height}, " +
            "constraints=${layout.layoutInput.constraints}, lineCount=${layout.lineCount}"
        assertTrue("NATIVE text must have nonzero geometry: $description", layout.size.height > 0 && layout.size.width > 0)
        assertTrue(description, layout.lineCount > 0)
        assertTrue(description, layout.layoutInput.softWrap)
        assertEquals("The last line must contain the complete label: $description", text.length,
            layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertFalse(description, layout.didOverflowHeight)
        assertTrue(description, layout.multiParagraph.height <= layout.size.height + 0.1f)
        assertTrue(description, natural.width >= layout.size.width - 0.1f)
        assertTrue(description, natural.height >= layout.size.height - 0.1f)
        for (line in 0 until layout.lineCount) {
            val lineDescription = "$description, line=$line, left=${layout.getLineLeft(line)}, right=${layout.getLineRight(line)}, " +
                "top=${layout.getLineTop(line)}, bottom=${layout.getLineBottom(line)}, baseline=${layout.getLineBaseline(line)}, " +
                "end=${layout.getLineEnd(line)}, visibleEnd=${layout.getLineEnd(line, visibleEnd = true)}"
            assertFalse(lineDescription, layout.isLineEllipsized(line))
            assertTrue(lineDescription, layout.getLineBottom(line) > layout.getLineTop(line))
            assertTrue(lineDescription, layout.getLineLeft(line) >= -0.1f)
            assertTrue(lineDescription, layout.getLineRight(line) <= natural.width + 0.1f)
            assertTrue(lineDescription, layout.getLineBottom(line) <= natural.height + 0.1f)
        }
        if (visible) assertUnclipped(node)
    }

    private fun findRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) repeat(view.childCount) { index ->
            findRoot(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private inner class PanelUi(
        val activity: ComponentActivity,
        private val view: ComposeView,
        val available: Rect,
        val choices: MutableList<PermissionChoice>,
        private val advanceFrame: () -> Unit
    ) {
        private fun nodes(): List<SemanticsNode> = requireNotNull(findRoot(view)).semanticsOwner
            .getAllSemanticsNodes(mergingEnabled = false)
        fun taggedOrNull(tag: String): SemanticsNode? = nodes().singleOrNull {
            it.config.getOrNull(SemanticsProperties.TestTag) == tag
        }
        fun tagged(tag: String): SemanticsNode = requireNotNull(taggedOrNull(tag)) { "Missing $tag" }
        fun textNode(text: String): SemanticsNode = nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == text } == true &&
                it.config.contains(SemanticsActions.GetTextLayoutResult)
        }
        fun scrollValue(tag: String): Float = requireNotNull(tagged(tag).config
            .getOrNull(SemanticsProperties.VerticalScrollAxisRange)).value()
        fun scrollMaximum(tag: String): Float = requireNotNull(tagged(tag).config
            .getOrNull(SemanticsProperties.VerticalScrollAxisRange)).maxValue()
        fun settle() = repeat(24) { advanceFrame() }
        fun awaitUi(message: String, condition: () -> Boolean) {
            repeat(100) {
                advanceFrame()
                if (condition()) return
            }
            fail("$message did not complete; nodes=${nodes().map { it.config }}")
        }
        fun assertFixedActions() {
            assertEquals("Normal height must keep the outer panel stationary", 0f, scrollMaximum(PANEL_SCROLL), 0f)
            assertInside(tagged(HEADER).layoutBounds(), available)
            assertInside(tagged(ACTIONS).layoutBounds(), available)
            for ((tag, _) in choiceTags) {
                assertInside(tagged(tag).layoutBounds(), available)
                assertTrue("Every choice needs its full touch height", tagged(tag).layoutBounds().height >= 44f)
                assertUnclipped(tagged(tag))
            }
        }
        fun assertAllLabelsFit(visible: Boolean = true) {
            for ((tag, resource) in listOf(REJECT to R.string.chat_perm_deny, ONCE to R.string.chat_perm_allow_once,
                SESSION to R.string.chat_perm_session_allow)) {
                val text = textNode(activity.getString(resource))
                assertCompleteText(text, visible)
                assertInside(text.layoutBounds(), tagged(tag).layoutBounds())
            }
        }
        fun assertLastLineVisible(text: String, viewport: Rect) {
            val node = textNode(text)
            val layout = node.textLayout()
            val last = layout.lineCount - 1
            val bounds = node.layoutBounds()
            assertTrue("The end of the text must scroll into view",
                bounds.top + layout.getLineTop(last) >= viewport.top - 0.1f &&
                    bounds.top + layout.getLineBottom(last) <= viewport.bottom + 0.1f)
        }
        fun edgeOf(rect: Rect): Offset = Offset(rect.right - 2f, rect.center.y)
        fun tapAllChoices(atEdge: Boolean = false) {
            for ((index, entry) in choiceTags.withIndex()) {
                val bounds = tagged(entry.first).layoutBounds()
                tap(if (atEdge) edgeOf(bounds) else bounds.center)
                assertEquals("Each real touch must resolve exactly once", choiceTags.take(index + 1).map { it.second }, choices)
            }
        }
        fun tap(position: Offset) {
            gesture(listOf(position, position), dragging = false)
            settle()
        }
        private fun swipe(
            viewport: Rect,
            towardEnd: Boolean,
            x: Float = viewport.left + 8f,
            distance: Float = viewport.height - 16f
        ) {
            assertTrue("A gesture needs visible scroll space", viewport.height > 24f)
            val startY = if (towardEnd) viewport.bottom - 8f else viewport.top + 8f
            val endY = startY + (if (towardEnd) -distance else distance)
            val positions = (0..12).map { step -> Offset(x, startY + (endY - startY) * step / 12f) }
            gesture(positions + List(5) { positions.last() }, dragging = true)
        }
        fun scrollToEnd(tag: String) {
            repeat(60) {
                if (scrollValue(tag) >= scrollMaximum(tag) - 0.5f) return
                swipe(tagged(tag).boundsInRoot, towardEnd = true)
            }
            fail("$tag did not reach its end: ${scrollValue(tag)} / ${scrollMaximum(tag)}")
        }
        fun reveal(tag: String) {
            repeat(30) {
                val bounds = tagged(tag).layoutBounds()
                val viewport = tagged(PANEL_SCROLL).boundsInRoot
                if (bounds.top >= viewport.top - 0.1f && bounds.bottom <= viewport.bottom + 0.1f) return
                assertTrue("The complete button must fit the fallback viewport", bounds.height <= viewport.height)
                val towardEnd = bounds.bottom > viewport.bottom
                val needed = if (towardEnd) bounds.bottom - viewport.bottom else viewport.top - bounds.top
                val margin = minOf(4f, (viewport.height - bounds.height) / 4f)
                val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
                val distance = minOf(needed + margin + touchSlop, viewport.height - 16f)
                swipe(viewport, towardEnd, x = viewport.right - 8f, distance = distance)
            }
            fail("Could not scroll $tag fully into view: ${tagged(tag).layoutBounds()}")
        }
        private fun gesture(positions: List<Offset>, dragging: Boolean) {
            val root = requireNotNull(findRoot(view)) as View
            val downTime = SystemClock.uptimeMillis()
            val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            for ((index, position) in positions.withIndex()) {
                val action = when (index) {
                    0 -> MotionEvent.ACTION_DOWN
                    positions.lastIndex -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_MOVE
                }
                val coordinates = MotionEvent.PointerCoords().apply {
                    x = position.x
                    y = position.y
                    pressure = 1f
                    size = 1f
                }
                val eventTime = downTime + index * (if (dragging) 32L else 16L)
                val event = MotionEvent.obtain(downTime, eventTime,
                    action, 1, arrayOf(pointer), arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, 0)
                try {
                    root.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
                advanceFrame()
            }
            settle()
        }
    }

    private fun render(
        width: Int = 400,
        height: Int = 720,
        bottomReserve: Int = 200,
        fontScale: Float = 1f,
        request: PendingToolPermission = request(),
        inspect: PanelUi.() -> Unit
    ) = runTest(timeout = 20.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val looper = shadowOf(Looper.getMainLooper())
        val choices = mutableListOf<PermissionChoice>()
        var frame = 0L
        val ui = PanelUi(activity, view, Rect(0f, 0f, width.toFloat(), (height - bottomReserve).toFloat()), choices) {
            repeat(4) { looper.runOneTask() }
            Snapshot.sendApplyNotifications()
            advanceTimeBy(16)
            runCurrent()
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
            Snapshot.sendApplyNotifications()
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            findRoot(view)?.measureAndLayoutForTest()
        }
        try {
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    AIEditorTheme(darkTheme = false) {
                        Box(Modifier.fillMaxSize()) {
                            AnimatedVisibility(visible = true, modifier = Modifier.align(Alignment.BottomCenter)
                                .fillMaxWidth().padding(bottom = bottomReserve.dp)) {
                                ToolPermissionPanel(request = request, onChoice = { choices += it },
                                    sessionTitle = "Session",
                                    modifier = Modifier.testTag("permission_panel"))
                            }
                        }
                    }
                }
            }
            activity.setContentView(view)
            ui.awaitUi("Initial permission layout") { ui.taggedOrNull(ONCE) != null }
            ui.settle()
            ui.inspect()
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            runCurrent()
            controller.pause().stop().destroy()
        }
    }

    private companion object {
        const val HEADER = "tool_permission_header"
        const val BODY = "tool_permission_body"
        const val ACTIONS = "tool_permission_actions"
        const val REJECT = "tool_permission_reject"
        const val ONCE = "tool_permission_once"
        const val SESSION = "tool_permission_session"
        const val PANEL_SCROLL = "tool_permission_panel_scroll"
        val choiceTags = listOf(REJECT to PermissionChoice.REJECT, ONCE to PermissionChoice.ONCE,
            SESSION to PermissionChoice.ALWAYS_SESSION)
    }
}
