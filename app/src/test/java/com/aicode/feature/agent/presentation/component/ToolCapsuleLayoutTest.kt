package com.aicode.feature.agent.presentation.component

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.model.ChatSession
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.MessageRole
import com.aicode.feature.agent.presentation.SubAgentInteractionStatus
import com.aicode.feature.agent.presentation.SubAgentInteractionSummary
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
// Legacy graphics 以字符数模拟字宽；这里只验证真实 Compose 的尺寸与语义，不作字形渲染验收。
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class)
class ToolCapsuleLayoutTest {
    @Test
    fun capsuleEntranceKeepsHorizontalGeometryAtEveryProgress() {
        for (progress in listOf(0f, 0.2f, 0.4f, 0.6f, 0.8f, 1f)) {
            var left = Float.NaN
            var width = Float.NaN
            measure(width = 320) {
                CapsuleEntrance(progress) {
                    Box(Modifier.size(ChatStyle.toolCapsuleWidth, 32.dp).onGloballyPositioned { coordinates ->
                        val start = coordinates.localToRoot(Offset.Zero)
                        val end = coordinates.localToRoot(Offset(coordinates.size.width.toFloat(), 0f))
                        left = start.x
                        width = end.x - start.x
                    })
                }
            }
            assertEquals("Horizontal position at progress=$progress", 0f, left, 0.01f)
            assertEquals("Horizontal scale at progress=$progress", 196f, width, 0.01f)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun differentTitlesAndAnEmptyChevronKeepFourColumnsAligned() {
        val titles = listOf("检查项目结构", "读取配置文件", "调整图标间距", "读取文件")
        val texts = measure(width = 304, inspect = { nodes ->
            val icons = nodes.filter { it.config.contains(SemanticsProperties.ContentDescription) }.map { it.boundsInRoot }
            val status = icons.filter { it.width == 16f }
            val arrows = icons.filter { it.width == 18f }
            assertEquals(4, status.size)
            assertEquals(3, arrows.size)
            status.forEach { assertEquals(24f, it.center.x, 0.01f) }
            arrows.forEach { assertEquals(171f, it.center.x, 0.01f) }
        }) {
            Column {
                ToolMessageBody(message("one").copy(toolName = "todo", toolActionTitle = titles[0]), durationMs = 50)
                ToolMessageBody(message("two").copy(toolName = "Bash", toolActionTitle = titles[1]), durationMs = 600)
                ToolMessageBody(message("three").copy(toolActionTitle = titles[2]), durationMs = 3_599_000)
                ToolCapsuleRow(message("four"), running = false, title = titles[3], durationText = "—",
                    interaction = Modifier, modifier = Modifier.padding(horizontal = 4.dp)) {}
            }
        }
        val (labels, timers) = texts.partition { it.layout.layoutInput.text.text in titles }
        assertEquals(4, labels.size)
        assertEquals(4, timers.size)
        labels.forEach {
            assertEquals(36f, it.bounds.left, 0.01f)
            assertEquals(TextAlign.Start, it.layout.layoutInput.style.textAlign)
            assertEquals(labels.first().bounds.right, it.bounds.right, 0.01f)
            assertFalse("Title must fit the 196dp capsule: ${describeTexts(texts)}", it.layout.didOverflowWidth)
            assertFalse("Title must not be ellipsized: ${describeTexts(texts)}", it.layout.isLineEllipsized(0))
        }
        assertEquals(listOf("0.1s", "0.6s", "59:59", "—"), timers.map { it.layout.layoutInput.text.text })
        timers.forEach {
            assertEquals(158f, it.bounds.right, 0.01f)
            assertFalse(it.layout.isLineEllipsized(0))
            assertEquals(TextAlign.End, it.layout.layoutInput.style.textAlign)
            assertEquals(labels.first().bounds.right + 4f, it.bounds.left, 0.01f)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun timerDigitChangesKeepTitleAndDurationStartStableOnNarrowScreens() {
        val actionTitle = "检查工具胶囊标题与计时读数的布局，确保长标题在窄屏中显示稳定"
        for (fontScale in listOf(1f, 1.5f)) {
            var titleBounds: Rect? = null
            var durationBounds: Rect? = null
            for (duration in listOf(100L, 9_900L, 10_000L, 59_900L, 60_000L, 3_599_000L, 3_600_000L, 359_999_000L)) {
                val texts = measure(width = 320, fontScale = fontScale) {
                    ToolMessageBody(message().copy(toolActionTitle = actionTitle), durationMs = duration)
                }
                val title = texts.single { it.layout.layoutInput.text.text == actionTitle }
                val timer = texts.single { it.layout.layoutInput.text.text == formatToolDuration(duration) }
                assertTrue("Title must retain visible space: ${describeTexts(texts)}", title.bounds.width > 0f)
                assertTrue("Title and timer must keep their gap: ${describeTexts(texts)}", title.bounds.right + 4f <= timer.bounds.left + 0.01f)
                assertFalse("Timer must fit: ${describeTexts(texts)}", timer.layout.isLineEllipsized(0))
                assertTrue("Timer stays in the capsule", timer.bounds.right <= 320f)
                titleBounds?.let { assertEquals("Title must not move when the duration grows", it, title.bounds) }
                durationBounds?.let {
                    assertEquals("Timer starts in the same place", it.left, timer.bounds.left, 0.01f)
                    if (duration < 3_600_000L) assertEquals("Seconds and minutes use the same slot", it, timer.bounds)
                    else assertTrue("Hours expand to the right", timer.bounds.right > it.right)
                }
                titleBounds = title.bounds
                if (durationBounds == null) durationBounds = timer.bounds
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun englishPendingAndElapsedTimeKeepTheSameTitleWidth() {
        assertStatusTransition("Pending")
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chinesePendingAndElapsedTimeKeepTheSameTitleWidth() {
        assertStatusTransition("等待执行")
    }

    private fun assertStatusTransition(waitingLabel: String) {
        for (fontScale in listOf(1f, 1.5f)) {
            var titleBounds: Rect? = null
            var statusBounds: Rect? = null
            val states = listOf(
                Triple("", 9_900L, "9.9s"),
                Triple(null, 10_000L, "10.0s"),
                Triple(null, null, "—"),
                Triple("", null, waitingLabel)
            )
            for ((liveOutput, duration, label) in states) {
                val texts = measure(width = 320, fontScale = fontScale) {
                    ToolMessageBody(message().copy(toolActionTitle = "查看系统版本"), liveOutput = liveOutput, durationMs = duration)
                }
                val title = texts.single { it.layout.layoutInput.text.text == "查看系统版本" }
                assertFalse("All six characters should fit: ${describeTexts(texts)}", title.layout.isLineEllipsized(0))
                val status = texts.single { it.layout.layoutInput.text.text == label }
                assertFalse("Status must remain fully visible: ${describeTexts(texts)}", status.layout.isLineEllipsized(0))
                assertTrue("Title must stay separate from status", title.bounds.right + 4f <= status.bounds.left + 0.01f)
                titleBounds?.let { assertEquals("Waiting and timing share the same title slot", it, title.bounds) }
                statusBounds?.let {
                    assertEquals(it.left, status.bounds.left, 0.01f)
                    if (label == waitingLabel) assertTrue("Waiting gets more room", status.bounds.right > it.right)
                    else assertEquals("Seconds and unknown time share a slot", it, status.bounds)
                }
                titleBounds = title.bounds
                statusBounds = status.bounds
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN")
    fun missingTitleUsesSixCharactersWhileExistingNamesArePreserved() {
        val texts = measure(width = 304) {
            Column {
                ToolMessageBody(message("one").copy(toolName = "Bash", toolActionTitle = null), durationMs = 1)
                ToolMessageBody(message("two").copy(toolActionTitle = "核对签名"), durationMs = 20)
                ToolMessageBody(message("three").copy(toolActionTitle = "核对文件签名信息"), durationMs = 30)
            }
        }
        val titles = texts.filter { it.layout.layoutInput.text.text != "0.1s" }
        assertEquals(listOf("执行终端命令", "核对签名", "核对文件签名信息"), titles.map { it.layout.layoutInput.text.text })
        assertFalse(titles.first().layout.isLineEllipsized(0))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun fractionalDensityKeepsSixCharacterTitleAtLargerFontScale() {
        val title = "核对运行资源"
        val texts = measure(width = 600, density = 1.875f, fontScale = 1.3f) {
            ToolMessageBody(message().copy(toolActionTitle = title), durationMs = 100)
        }
        val label = texts.single { it.layout.layoutInput.text.text == title }
        val timer = texts.single { it.layout.layoutInput.text.text == "0.1s" }
        val em = with(label.layout.layoutInput.density) { label.layout.layoutInput.style.fontSize.toPx() }
        assertTrue(describeTexts(texts), label.bounds.width >= 6 * em)
        assertFalse(describeTexts(texts), label.layout.isLineEllipsized(0))
        assertEquals(label.bounds.right + 8f, timer.bounds.left, 0.01f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowParentPreservesLongTimerAndTheGap() {
        val title = "核对运行资源"
        val texts = measure(width = 184) {
            ToolMessageBody(message().copy(toolActionTitle = title), durationMs = 359_999_000L)
        }
        val label = texts.single { it.layout.layoutInput.text.text == title }
        val timer = texts.single { it.layout.layoutInput.text.text == "99:59:59" }
        assertTrue(label.bounds.width > 0f)
        assertEquals(label.bounds.right + 4f, timer.bounds.left, 0.01f)
        assertFalse(timer.layout.isLineEllipsized(0))
        assertEquals(184f - 8f - 38f, timer.bounds.right, 0.01f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun collapsedToolBodyHas32DpHeightWithTheThemeLabelSize() {
        lateinit var body: Rect
        var expectedLabelSize = TextUnit.Unspecified
        val texts = measure {
            expectedLabelSize = MaterialTheme.typography.labelLarge.fontSize
            Box(Modifier.onGloballyPositioned { body = it.boundsInRoot() }) {
                ToolMessageBody(message(), expandedOverride = false, durationMs = 100)
            }
        }

        assertEquals("body=$body; ${describeTexts(texts)}", 32f, body.height, 0.01f)
        val title = texts.single { it.layout.layoutInput.text.text == "Inspect file" }
        assertEquals(expectedLabelSize, title.layout.layoutInput.style.fontSize)
        assertFalse(title.layout.didOverflowHeight)
    }

    @Test
    fun enlargedFontKeepsItsSizeAndFitsVerticallyInTheGrowingBody() {
        lateinit var body: Rect
        var expectedLabelSize = TextUnit.Unspecified
        val texts = measure(fontScale = 3f) {
            expectedLabelSize = MaterialTheme.typography.labelLarge.fontSize
            Box(Modifier.onGloballyPositioned { body = it.boundsInRoot() }) {
                ToolMessageBody(message(), expandedOverride = false, durationMs = 100)
            }
        }

        assertTrue("Large text must grow the 32dp minimum", body.height > 32f)
        val title = texts.single { it.layout.layoutInput.text.text == "Inspect file" }
        assertEquals(expectedLabelSize, title.layout.layoutInput.style.fontSize)
        assertEquals(3f, title.layout.layoutInput.density.fontScale, 0f)
        assertEquals("Only the title and duration are visible while collapsed", 2, texts.size)
        texts.forEach {
            assertFalse("body=$body; ${describeTexts(texts)}", it.layout.didOverflowHeight)
            assertTrue("The full text layout must fit", it.bounds.height >= it.layout.size.height - 0.01f)
            assertTrue("Top padding must survive font scaling", it.bounds.top >= body.top + 4f - 0.01f)
            assertTrue("Bottom padding must survive font scaling", it.bounds.bottom <= body.bottom - 4f + 0.01f)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun onlyConsecutiveToolsUseThe4DpGap() {
        lateinit var standaloneBody: Rect
        lateinit var first: Rect
        lateinit var second: Rect
        val texts = measure {
            Column {
                Box(Modifier.onGloballyPositioned { standaloneBody = it.boundsInRoot() }) {
                    ToolMessageBody(message("standalone"), expandedOverride = false, durationMs = 100)
                }
                Box(Modifier.onGloballyPositioned { first = it.boundsInRoot() }) {
                    AgentMessageItem(message("first"), nextIsTool = true, toolExpandedOverride = false, toolDurationMs = 100)
                }
                Box(Modifier.onGloballyPositioned { second = it.boundsInRoot() }) {
                    AgentMessageItem(message("second"), toolExpandedOverride = false, toolDurationMs = 100)
                }
            }
        }

        assertEquals("body=$standaloneBody; ${describeTexts(texts)}", 32f, standaloneBody.height, 0.01f)
        assertEquals(36f, first.height, 0.01f)
        assertEquals(40f, second.height, 0.01f)
        assertEquals(4f, first.height - standaloneBody.height, 0.01f)
        assertEquals(8f, second.height - standaloneBody.height, 0.01f)
        assertEquals(4f, second.top - (first.top + standaloneBody.height), 0.01f)
    }

    @Test
    fun collapsedSubAgentGroupShowsCompactActivityAndCounts() {
        val summaries = listOf(
            SubAgentInteractionSummary("coder", title = "Implement layout", agentName = "编码员", status = SubAgentInteractionStatus.COMPLETED),
            SubAgentInteractionSummary("reviewer", title = "Review layout", agentName = "审核员", status = SubAgentInteractionStatus.COMPLETED),
            SubAgentInteractionSummary("explorer", title = "Find components", agentName = "Explore", status = SubAgentInteractionStatus.COMPLETED)
        )
        val texts = measure {
            CompositionLocalProvider(LocalSubAgentCardHost provides SubAgentCardHost(
                summaries = summaries.associateBy { it.subSessionId }
            )) {
                SubAgentGroupCapsule(
                    capsules = summaries.map {
                        SubAgentTimelineCapsule(it.subSessionId, anchorMessageId = null, title = "Fallback task", fallbackAgentName = "Fallback agent")
                    },
                    expanded = false,
                    onToggle = {}
                )
            }
        }

        val rendered = texts.map { it.layout.layoutInput.text.text }
        val counts = texts.firstOrNull { it.layout.layoutInput.text.text.contains("3") && !it.layout.layoutInput.text.text.contains("Fallback") }
        val activity = texts.firstOrNull { it.layout.layoutInput.text.text.contains("Implement layout") }
        assertTrue("Expected a compact count for all three members, rendered=$rendered", counts != null)
        assertTrue("Expected the focused member activity, rendered=$rendered", activity != null)
        assertFalse(counts!!.layout.didOverflowHeight)
        assertFalse(activity!!.layout.didOverflowHeight)
        assertTrue(counts.bounds.height > 0f)
        assertTrue(activity.bounds.height > 0f)
        assertTrue(texts.none { "Fallback" in it.layout.layoutInput.text.text })
    }

    @Test
    fun childCardAndSidebarShowTheSameRealNameAboveTheTaskWhileRootTitleStaysUnchanged() {
        val summary = SubAgentInteractionSummary("coder", title = "Implement compact tools", agentName = "编码员",
            status = SubAgentInteractionStatus.COMPLETED)
        val texts = measure {
            Column {
                CompositionLocalProvider(LocalSubAgentCardHost provides SubAgentCardHost(summaries = mapOf("coder" to summary))) {
                    SubAgentInteractionCapsule("coder", fallbackAgentName = "Fallback agent")
                }
                ChatSessionRow(
                    session = ChatSession("coder", summary.title, 0, 0, parentId = "parent", subagentType = summary.agentName),
                    selected = false, onClick = {}, onLongClick = {}
                )
                ChatSessionRow(
                    session = ChatSession("parent", "Parent title", 0, 0, subagentType = "not a child"),
                    selected = false, onClick = {}, onLongClick = {}
                )
            }
        }
        val names = texts.filter { it.layout.layoutInput.text.text == "编码员" }
        val tasks = texts.filter { it.layout.layoutInput.text.text == summary.title }
        assertEquals(2, names.size)
        assertEquals(2, tasks.size)
        names.zip(tasks).forEach { (name, task) -> assertTrue(name.bounds.top < task.bounds.top) }
        assertEquals(1, texts.count { it.layout.layoutInput.text.text == "Parent title" })
        assertTrue(texts.none { it.layout.layoutInput.text.text in setOf("Fallback agent", "not a child") })
    }

    @Test
    fun completionStatisticsAndContextRingWaitTogetherEvenWhenActionsAreHidden() {
        val reply = AgentUIMessage(
            id = "reply", role = MessageRole.ASSISTANT, content = "",
            contextInputTokens = 20, contextInputBudget = 1_000,
            attachments = listOf(AgentAttachment("report.txt", "/work/report.txt", "", "text/plain", 10, false)),
        )
        for (settled in listOf(false, true)) {
            val texts = measure {
                AgentMessageItem(
                    message = reply,
                    showActions = false,
                    playbackSettled = settled,
                    taskDurationMs = 42_000,
                    turnUsage = TurnUsage(1_000, 200, 940),
                )
            }.map { it.layout.layoutInput.text.text }
            assertTrue("report.txt" in texts)
            for (statistic in listOf("↑1.0k ↓200", "94%", "42s", "≈2%")) {
                assertEquals("statistic=$statistic; texts=$texts", settled, statistic in texts)
            }
        }
    }

    private fun message(id: String = "tool") = AgentUIMessage(
        id = id,
        role = MessageRole.TOOL,
        content = "File inspected",
        timestamp = 0,
        toolName = "readFile",
        toolArgs = "{\"path\":\"/workspace/file.txt\"}",
        toolActionTitle = "Inspect file"
    )

    private data class MeasuredText(val bounds: Rect, val layout: TextLayoutResult)

    private fun describeTexts(texts: List<MeasuredText>): String = texts.joinToString { measured ->
        val layout = measured.layout
        val input = layout.layoutInput
        "text=${input.text}, size=${layout.size}, fontSize=${input.style.fontSize}, " +
            "lineHeight=${input.style.lineHeight}, density=${input.density.density}, " +
            "fontScale=${input.density.fontScale}, bounds=${measured.bounds}, lines=${layout.lineCount}, " +
            "overflowWidth=${layout.didOverflowWidth}, overflowHeight=${layout.didOverflowHeight}"
    }

    private fun measure(
        fontScale: Float = 1f,
        width: Int = 1_000,
        density: Float = 1f,
        inspect: (List<SemanticsNode>) -> Unit = {},
        content: @Composable () -> Unit
    ): List<MeasuredText> {
        val choreographerPaused = ShadowChoreographer.isPaused()
        ShadowChoreographer.setPaused(true)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        try {
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(density = density, fontScale = fontScale)) {
                    AIEditorTheme(darkTheme = false, content = content)
                }
            }
            activity.setContentView(view)
            // Metadata is prepared off-main; it can change the chevron, not the collapsed height.
            repeat(3) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(2_000, View.MeasureSpec.AT_MOST)
                )
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            }
            val root = view.getChildAt(0) as ViewRootForTest
            root.measureAndLayoutForTest()
            val nodes = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
            inspect(nodes)
            return nodes.mapNotNull { node ->
                val getLayout = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
                    ?: return@mapNotNull null
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(getLayout(layouts))
                MeasuredText(node.boundsInRoot, layouts.single())
            }
        } finally {
            try {
                view.disposeComposition()
                controller.pause().stop().destroy()
                shadowOf(Looper.getMainLooper()).idle()
            } finally {
                ShadowChoreographer.setPaused(choreographerPaused)
            }
        }
    }
}
