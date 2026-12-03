package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.text.format.Formatter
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.core.util.LogLevel
import com.aicode.feature.settings.presentation.AiLogBlock
import com.aicode.feature.settings.presentation.AiLogDetail
import com.aicode.feature.settings.presentation.LogFileItem
import com.aicode.feature.settings.presentation.LogLevelFilter
import com.aicode.feature.settings.presentation.LogSourceTab
import com.aicode.feature.settings.presentation.LogViewerUiState
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w720dp-h1200dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class LogSettingsSectionTest {
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    @Test(timeout = 30_000)
    fun narrowEmptyAndErrorStatesKeepSourcesSearchRefreshAndActionsInTheViewport() = render(
        initial = LogViewerUiState(), width = 320, height = 640
    ) {
        listOf("log-source-APP", "log-source-AI", "log-source-CRASH", "log-search", "log-refresh", "log-actions", "log-follow")
            .forEach(::assertVisible)
        click("log-refresh")
        verify(exactly = 1) { refresh(false) }
        state = state.copy(error = label(R.string.log_operation_failed))
        pump(24)
        assertTrue(hasText(label(R.string.log_operation_failed)))
        assertVisible("log-refresh")
        click("log-refresh")
        verify(exactly = 2) { refresh(false) }
        click("log-source-AI")
        verify(exactly = 1) { selectSource(LogSourceTab.AI) }
        assertVisible("log-ai-recording-disabled")
        assertVisible("log-refresh")
    }

    @Config(qualifiers = "en-rUS-w1000dp-h900dp")
    @Test(timeout = 30_000)
    fun wideLayoutKeepsTheListAndFileMetadataInsideItsOwnViewport() = render(width = 1000, height = 900) {
        listOf("log-viewer", "log-source-APP", "log-source-AI", "log-source-CRASH", "log-file-picker", "log-list", "log-refresh", "log-actions")
            .forEach(::assertVisible)
        click("log-file-picker")
        val first = state.files.first()
        assertTrue(hasText(first.displayName))
        assertTrue(texts().any { it.contains(Formatter.formatShortFileSize(activity, first.sizeBytes)) })
        assertTrue(hasText(first.fileName))
        assertVisible("log-file-${first.fileName}")
        click("log-file-${state.files.last().fileName}")
        verify(exactly = 1) { selectFile("app-b.txt") }
        assertEquals("app-b.txt", state.selectedFileName)
    }

    @Test(timeout = 30_000)
    fun appFiltersSubmitExactLevelTagAndMcpCallbacks() = render {
        for (level in LogLevelFilter.entries) {
            click("log-level-filter-${level.name}")
            verify(exactly = 1) { selectLevel(level) }
            assertEquals(level, state.levelFilter)
        }
        click("log-tag-filter")
        click("log-tag-Client")
        verify(exactly = 1) { selectTag("Client") }
        assertEquals("Client", state.filterTag)
        click("log-clear-tag")
        verify(exactly = 1) { selectTag(null) }
        state = state.copy(filterServerName = "synthetic-mcp")
        pump(24)
        click("log-clear-mcp")
        verify(exactly = 1) { clearMcp() }
        assertNull(state.filterServerName)
    }

    @Test(timeout = 30_000)
    fun stackSearchKeepsItsHeaderAndFindNavigationPreservesContext() = render {
        click("log-follow")
        assertEquals(2, hostNodes().count { it.tag()?.startsWith("log-entry-") == true && it.tag()?.startsWith("log-entry-tag-") != true })
        val stack = hostNodes().single { it.tag()?.startsWith("log-stack-") == true }.tag()!!
        assertFalse(hasText(STACK))
        click(stack)
        assertTrue(hasText(STACK))
        click(stack)
        assertFalse(hasText(STACK))
        search("  stack-marker  ")
        assertTrue(hasText("first message"))
        assertFalse(hasText("second message"))
        assertTrue(hasText(STACK))
        search("message")
        click("log-search-mode")
        assertTrue(hasText("first message"))
        assertTrue(hasText("second message"))
        assertTrue(hasText(label(R.string.log_find_counter, 1, 2)))
        click("log-find-next")
        assertTrue(hasText(label(R.string.log_find_counter, 2, 2)))
        click("log-find-previous")
        assertTrue(hasText(label(R.string.log_find_counter, 1, 2)))
        assertEquals(ToggleableState.Off, node("log-follow").config[SemanticsProperties.ToggleableState])
        click("log-wrap")
        assertTrue(hasText(label(R.string.log_no_wrap)))
        verify(exactly = 0) { loadDetail(any()) }
    }

    @Test(timeout = 30_000)
    fun sourceAndFileChangesResetSearchFindAndStackExpansion() = render {
        click("log-follow")
        val stack = hostNodes().single { it.tag()?.startsWith("log-stack-") == true }.tag()!!
        click(stack)
        search("first")
        click("log-search-mode")
        click("log-source-AI")
        assertEquals("", searchText())
        assertTrue(hasText(label(R.string.log_search_mode_filter)))
        click("log-source-CRASH")
        assertEquals("", searchText())
        assertTrue(hasText("Synthetic crash trace"))
        click("log-source-APP")
        verify(exactly = 1) { selectSource(LogSourceTab.APP) }
        verify(exactly = 1) { selectSource(LogSourceTab.AI) }
        verify(exactly = 1) { selectSource(LogSourceTab.CRASH) }
        assertFalse(hasText(STACK))
        search("stack-marker")
        click("log-file-picker")
        click("log-file-app-b.txt")
        assertEquals("", searchText())
        assertFalse(hasText(STACK))
        assertEquals(ToggleableState.On, node("log-follow").config[SemanticsProperties.ToggleableState])
    }

    @Test(timeout = 30_000)
    fun paginationShowsTheEarlierCountAndLoadingAndTruncationWithoutLosingRefresh() = render {
        state = state.copy(totalLines = 2004, shownLines = 4, hasMoreEarlier = true, truncated = true)
        pump(24)
        assertTrue(hasText(label(R.string.log_load_earlier, LogViewerUiState.LOG_LINES_PAGE_STEP)))
        assertTrue(hasText(label(R.string.log_preview_truncated, LogViewerUiState.MAX_PREVIEW_CHARS)))
        click("log-load-earlier")
        verify(exactly = 1) { loadEarlier() }
        assertEquals(ToggleableState.Off, node("log-follow").config[SemanticsProperties.ToggleableState])
        state = state.copy(loading = true)
        pump(24)
        assertTrue(hasText(label(R.string.log_loading)))
        assertTrue(node("log-load-earlier").config.contains(SemanticsProperties.Disabled))
        state = state.copy(loading = false, shownLines = 1004)
        pump(24)
        assertTrue(hasText(label(R.string.log_show_last_lines, 1004, 2004)))
        assertVisible("log-refresh")
    }

    @Test(timeout = 30_000)
    fun aiCardsUseStableStringIdsWhenSequenceNumbersRepeatAndEarlierBlocksArePrepended() = render(initial = fixture(LogSourceTab.AI)) {
        click("log-follow")
        click("log-ai-toggle-request-b")
        verify(exactly = 1) { loadDetail("request-b") }
        verify(exactly = 0) { loadDetail("request-a") }
        assertNotNull(nodeOrNull("log-ai-loading-request-b"))
        assertFalse(hasText(label(R.string.log_ai_empty_body)))
        assertFalse(hasText(label(R.string.log_ai_detail_unavailable)))
        state = state.copy(aiDetailsLoading = emptySet(), aiBlockDetails = mapOf("request-b" to AiLogDetail(
            requestBody = "synthetic request B", responseBody = "synthetic response B", rawText = "synthetic raw B", truncated = true
        )))
        pump(24)
        assertNotNull(nodeOrNull("log-ai-truncated-request-b"))
        assertTrue(hasText(label(R.string.log_ai_detail_limit, LogViewerUiState.MAX_DETAIL_CHARS)))
        assertFalse(hasText("synthetic request B"))
        click("log-ai-request-request-b")
        assertTrue(hasText("synthetic request B"))
        click("log-ai-response-request-b")
        assertTrue(hasText("synthetic response B"))
        click("log-ai-copy-request-request-b")
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("synthetic request B", clipboard.primaryClip!!.getItemAt(0).text.toString())
        state = state.copy(aiBlocks = listOf(block("request-earlier", "earlier")) + state.aiBlocks,
            selectedFileIdentity = "same-ai-file-new-size-and-mtime")
        pump(24)
        reveal("log-ai-request-request-b")
        assertTrue(hasText("synthetic request B"))
        verify(exactly = 1) { loadDetail("request-b") }
        state = state.copy(selectedFileName = "ai-b.txt", selectedFileIdentity = "ai-b-identity")
        pump(24)
        assertFalse(hasText("synthetic request B"))
        assertNull(nodeOrNull("log-ai-request-request-b"))
    }

    @Test(timeout = 30_000)
    fun aiMetadataSearchAndErrorFilteringNeverFetchBodiesAndKeepRecordingHintForOldLogs() = render(initial = fixture(LogSourceTab.AI)) {
        click("log-follow")
        assertNotNull(nodeOrNull("log-ai-recording-disabled"))
        search("endpoint-b")
        assertNotNull(nodeOrNull("log-ai-request-b"))
        assertNull(nodeOrNull("log-ai-request-a"))
        search("2026-11-29")
        click("log-ai-errors")
        assertNotNull(nodeOrNull("log-ai-request-b"))
        assertNull(nodeOrNull("log-ai-request-a"))
        search("503")
        assertNotNull(nodeOrNull("log-ai-request-b"))
        assertTrue(hasText(label(R.string.log_ai_stream_badge)))
        search("missing metadata")
        assertTrue(hasText(label(R.string.log_no_match)))
        assertNotNull(nodeOrNull("log-ai-recording-disabled"))
        assertVisible("log-refresh")
        verify(exactly = 0) { loadDetail(any()) }
    }

    @Test(timeout = 30_000)
    fun singleAndAllExportsRequireConfirmationAndRawCrashOptInForEveryExport() = render {
        for (all in listOf(false, true)) {
            val action = if (all) "log-share-all" else "log-share-current"
            val callback = if (all) shareAll else shareCurrent
            openAction(action)
            assertTrue(hasText(label(R.string.log_share_warning)))
            assertTrue(hasText(label(R.string.log_share_raw_crash_warning)))
            assertEquals(ToggleableState.Off, node("log-share-raw").config[SemanticsProperties.ToggleableState])
            verify(exactly = 0) { callback(any()) }
            click("log-cancel-share")
            verify(exactly = 0) { callback(any()) }
            openAction(action)
            click("log-confirm-share")
            verify(exactly = 1) { callback(false) }
            openAction(action)
            assertEquals(ToggleableState.Off, node("log-share-raw").config[SemanticsProperties.ToggleableState])
            click("log-share-raw")
            verify(exactly = 0) { callback(true) }
            click("log-confirm-share")
            verify(exactly = 1) { callback(true) }
        }
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test(timeout = 30_000)
    fun fileAndCategoryAndAllDeletionOnlySubmitAfterTheirSecondConfirmation() = render {
        click("log-file-picker")
        click("log-delete-app-a.txt")
        assertTrue(hasText(label(R.string.log_delete_file_confirm, "app-a.txt")))
        verify(exactly = 0) { deleteFile(any()) }
        click("log-cancel-delete")
        verify(exactly = 0) { deleteFile(any()) }
        openAction("log-delete-current")
        click("log-confirm-delete")
        verify(exactly = 1) { deleteFile("app-a.txt") }
        for (currentOnly in listOf(true, false)) {
            val action = if (currentOnly) "log-clear-current" else "log-clear-all"
            openAction(action)
            assertTrue(hasText(label(if (currentOnly) R.string.log_clear_current_confirm else R.string.log_clear_all_confirm)))
            verify(exactly = 0) { clearLogs(currentOnly) }
            click("log-cancel-delete")
            verify(exactly = 0) { clearLogs(currentOnly) }
            openAction(action)
            click("log-confirm-delete")
            verify(exactly = 1) { clearLogs(currentOnly) }
        }
    }

    @Test(timeout = 30_000)
    fun recordingLevelRemainsSixSingleChoiceMinimumLevels() = render {
        click("log-recording-level")
        val radios = nodes().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }
        assertEquals(6, radios.size)
        assertEquals(1, radios.count { it.config.getOrNull(SemanticsProperties.Selected) == true })
        click("log-level-DEBUG")
        verify(exactly = 1) { setLevel(LogLevel.DEBUG) }
        assertEquals(LogLevel.DEBUG, current)
        click("log-recording-level")
        assertEquals(true, node("log-level-DEBUG").config.getOrNull(SemanticsProperties.Selected))
        assertEquals(6, nodes().count { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton })
    }

    @Test(timeout = 45_000)
    fun followSwitchPreservesScrollAndPollingRequiresTheCurrentResumedLogPage() = render(initial = longFixture()) {
        pump(200)
        verify(exactly = 1) { refresh(true) }
        click("log-follow")
        assertTrue(requireNotNull(node("log-list").config[SemanticsActions.ScrollToIndex].action).invoke(10))
        pump(24)
        val scroll = node("log-list").config[SemanticsProperties.VerticalScrollAxisRange].value()
        state = state.copy(content = state.content + "\n2026-11-29 10:59:00.001 INFO [Client] appended message",
            selectedFileIdentity = "same-app-file-new-size-and-mtime", totalLines = 101, shownLines = 101)
        pump(200)
        assertEquals(scroll, node("log-list").config[SemanticsProperties.VerticalScrollAxisRange].value(), 0.5f)
        verify(exactly = 1) { refresh(true) }
        click("log-refresh")
        verify(exactly = 1) { refresh(false) }
        click("log-follow")
        visible = false
        pump(200)
        verify(exactly = 1) { refresh(true) }
        verify(atLeast = 1) { activeChanged(false) }
        visible = true
        pump(200)
        verify(exactly = 2) { refresh(true) }
        lifecycle.registry.currentState = Lifecycle.State.STARTED
        pump(200)
        verify(exactly = 2) { refresh(true) }
        assertTrue(node("log-refresh").config.contains(SemanticsProperties.Disabled))
        lifecycle.registry.currentState = Lifecycle.State.RESUMED
        pump(200)
        verify(exactly = 3) { refresh(true) }
        verify(atLeast = 1) { activeChanged(true) }
    }

    @Test(timeout = 45_000)
    fun followRefreshAlsoWorksForAiAndCrashAndStopsForAnOutgoingAnimatedPage() {
        for (source in listOf(LogSourceTab.AI, LogSourceTab.CRASH)) render(initial = fixture(source)) {
            pump(200)
            verify(exactly = 1) { refresh(true) }
            visible = false
            pump(220)
            verify(exactly = 1) { refresh(true) }
            assertTrue(node("log-refresh").config.contains(SemanticsProperties.Disabled))
        }
    }

    private class ViewerLifecycle : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private class Ui(
        val activity: ComponentActivity,
        private val view: ComposeView,
        initial: LogViewerUiState,
        private val advance: (Int) -> Unit
    ) {
        var state by mutableStateOf(initial)
        var current by mutableStateOf(LogLevel.INFO)
        var visible by mutableStateOf(true)
        val lifecycle = ViewerLifecycle()
        val selectSource = mockk<(LogSourceTab) -> Unit>(relaxed = true)
        val selectFile = mockk<(String) -> Unit>(relaxed = true)
        val selectLevel = mockk<(LogLevelFilter) -> Unit>(relaxed = true)
        val selectTag = mockk<(String?) -> Unit>(relaxed = true)
        val clearMcp = mockk<() -> Unit>(relaxed = true)
        val refresh = mockk<(Boolean) -> Unit>(relaxed = true)
        val loadEarlier = mockk<() -> Unit>(relaxed = true)
        val loadDetail = mockk<(String) -> Unit>(relaxed = true)
        val deleteFile = mockk<(String) -> Unit>(relaxed = true)
        val clearLogs = mockk<(Boolean) -> Unit>(relaxed = true)
        val shareCurrent = mockk<(Boolean) -> Unit>(relaxed = true)
        val shareAll = mockk<(Boolean) -> Unit>(relaxed = true)
        val setLevel = mockk<(LogLevel) -> Unit>(relaxed = true)
        val activeChanged = mockk<(Boolean) -> Unit>(relaxed = true)

        @Composable
        fun Content() {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                val active = rememberLogViewerActive(visible, activeChanged)
                LogSection(
                    current = current, onSelect = { setLevel(it); current = it }, state = state,
                    onSelectSource = { selectSource(it); state = fixture(it) },
                    onSelectFile = { selectFile(it); state = state.copy(selectedFileName = it, selectedFileIdentity = "$it-identity") },
                    onLevelFilterChange = { selectLevel(it); state = state.copy(levelFilter = it) },
                    onTagFilterChange = { selectTag(it); state = state.copy(filterTag = it) },
                    onClearFilter = { clearMcp(); state = state.copy(filterServerName = null) },
                    onRefresh = refresh, onLoadEarlier = loadEarlier,
                    onLoadAiDetail = { loadDetail(it); state = state.copy(aiDetailsLoading = state.aiDetailsLoading + it) },
                    onDeleteFile = deleteFile, onClearLogs = clearLogs,
                    onShareCurrent = shareCurrent, onShareAll = shareAll, isActive = active
                )
            }
        }

        fun pump(count: Int = 1) = advance(count)
        fun label(resource: Int, vararg args: Any) = activity.getString(resource, *args)
        private fun window(): View = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView ?: view
        fun nodes(): List<SemanticsNode> = requireNotNull(findRoot(window())).semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        fun hostNodes(): List<SemanticsNode> = requireNotNull(findRoot(view)).semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        fun nodeOrNull(tag: String) = nodes().singleOrNull { it.tag() == tag }
        fun node(tag: String) = requireNotNull(nodeOrNull(tag)) { "Missing $tag; tags=${nodes().mapNotNull { it.tag() }}" }
        fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { value -> value.text }.orEmpty() }
        fun hasText(text: String) = text in texts()

        fun click(tag: String) {
            reveal(tag)
            val target = generateSequence(node(tag)) { it.parent }.first { it.config.getOrNull(SemanticsActions.OnClick)?.action != null }
            assertFalse("$tag must be enabled", target.config.contains(SemanticsProperties.Disabled))
            assertTrue(requireNotNull(target.config[SemanticsActions.OnClick].action).invoke())
            pump(24)
        }

        fun reveal(tag: String) {
            repeat(20) { attempt ->
                val target = nodeOrNull(tag)
                if (target != null) {
                    var changed = false
                    for (ancestor in generateSequence(target.parent) { it.parent }) {
                        val action = ancestor.config.getOrNull(SemanticsActions.ScrollBy)?.action ?: continue
                        val viewport = ancestor.boundsInRoot
                        val left = target.positionInRoot.x
                        val top = target.positionInRoot.y
                        val dx = if (!ancestor.config.contains(SemanticsProperties.HorizontalScrollAxisRange)) 0f
                            else if (left < viewport.left) left - viewport.left else (left + target.size.width - viewport.right).coerceAtLeast(0f)
                        val dy = if (!ancestor.config.contains(SemanticsProperties.VerticalScrollAxisRange)) 0f
                            else if (top < viewport.top) top - viewport.top else (top + target.size.height - viewport.bottom).coerceAtLeast(0f)
                        if (dx != 0f || dy != 0f) { action.invoke(dx, dy); changed = true }
                    }
                    if (!changed) return
                } else {
                    val list = nodes().firstOrNull { it.tag() == "log-list" }
                    if (attempt == 0) list?.config?.getOrNull(SemanticsActions.ScrollToIndex)?.action?.invoke(0)
                    else list?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, 240f)
                }
                pump(12)
            }
            error("$tag was not revealed")
        }

        fun assertVisible(tag: String) {
            val target = node(tag)
            val bounds = target.boundsInRoot
            assertTrue("$tag has invalid bounds $bounds", bounds.width > 0f && bounds.height > 0f)
            assertTrue("$tag is outside ${window().width}x${window().height}: $bounds",
                target.positionInRoot.x >= 0f && target.positionInRoot.y >= 0f &&
                    target.positionInRoot.x + target.size.width <= window().width + 0.5f &&
                    target.positionInRoot.y + target.size.height <= window().height + 0.5f)
        }

        fun search(value: String) {
            val editor = hostNodes().single { it.config.getOrNull(SemanticsActions.SetText)?.action != null }
            assertTrue(requireNotNull(editor.config[SemanticsActions.SetText].action).invoke(AnnotatedString(value)))
            pump(24)
        }

        fun searchText() = hostNodes().single { it.config.contains(SemanticsProperties.EditableText) }
            .config[SemanticsProperties.EditableText].text

        fun openAction(tag: String) { click("log-actions"); click(tag) }
    }

    private fun render(
        initial: LogViewerUiState = fixture(LogSourceTab.APP),
        width: Int = 720,
        height: Int = 1200,
        inspect: Ui.() -> Unit
    ) = runTest(timeout = 40.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) { recomposer.runRecomposeAndApplyChanges() }
        var frame = 0L
        fun layout(target: View) {
            target.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            target.layout(0, 0, target.measuredWidth, target.measuredHeight)
            findRoot(target)?.measureAndLayoutForTest()
        }
        val ui = Ui(activity, view, initial) { count -> repeat(count) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            layout(view)
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::layout)
            if (clock.hasAwaiters) clock.sendFrame(++frame * 16_000_000L)
            runCurrent()
        } }
        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                val config = Configuration(LocalConfiguration.current).apply { screenWidthDp = width; screenHeightDp = height }
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalConfiguration provides config) {
                    AIEditorTheme(darkTheme = false) { ui.Content() }
                }
            }
            activity.setContentView(view)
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
        private const val STACK = "java.lang.IllegalStateException: stack-marker\n\tat synthetic.Client.run(Client.kt:9)"
        private const val APP_CONTENT = "2026-11-29 10:00:00.001 ERROR [Client] first message\n$STACK\n2026-11-29 10:00:01.001 INFO [Network] second message"
        private fun SemanticsNode.tag() = config.getOrNull(SemanticsProperties.TestTag)
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
        private fun block(id: String, suffix: String, error: Boolean = false) = AiLogBlock(
            id = id, seq = 7, requestTime = "2026-11-29 10:00:00", providerModel = "synthetic-model-$suffix",
            methodUrl = "POST https://example.invalid/endpoint-$suffix", responseHeader = if (error) "HTTP 503 synthetic failure" else "HTTP 200",
            responseTime = "2026-11-29 10:00:01", isError = error, isStream = error, fileIdentity = "ai-a-identity"
        )
        private fun fixture(source: LogSourceTab): LogViewerUiState {
            val prefix = source.name.lowercase()
            val files = listOf("a", "b").map { suffix -> LogFileItem(
                fileName = "$prefix-$suffix.txt", displayName = "Synthetic diagnostic file $prefix-$suffix",
                sizeBytes = 2048L, lastModified = 1_795_949_000_000L, identity = "$prefix-$suffix-identity"
            ) }
            return LogViewerUiState(source = source, files = files, selectedFileName = files.first().fileName,
                selectedFileIdentity = files.first().identity,
                content = when (source) { LogSourceTab.APP -> APP_CONTENT; LogSourceTab.CRASH -> "Synthetic crash trace"; LogSourceTab.AI -> "" },
                aiBlocks = if (source == LogSourceTab.AI) listOf(block("request-a", "a"), block("request-b", "b", error = true)) else emptyList(),
                totalLines = if (source == LogSourceTab.APP) 4 else 2, shownLines = if (source == LogSourceTab.APP) 4 else 2)
        }
        private fun longFixture() = fixture(LogSourceTab.APP).copy(content = (0 until 100).joinToString("\n") {
            "2026-11-29 10:00:00.001 INFO [Client] synthetic line $it"
        }, totalLines = 100, shownLines = 100)
    }
}
