package com.aicode.feature.settings.presentation.component

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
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
import com.aicode.feature.agent.data.local.dao.CallSummary
import com.aicode.feature.agent.data.local.dao.DayCallStats
import com.aicode.feature.agent.data.local.dao.ModelCallStats
import com.aicode.feature.agent.data.local.dao.ProviderCallStats
import com.aicode.feature.agent.data.local.dao.RecentCallRecord
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aicode.feature.settings.presentation.TokenStatsPeriod
import com.aicode.feature.settings.presentation.TokenStatsUiState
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w900dp-h2000dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class TokenStatsSectionTest {
    @Test(timeout = 60_000)
    fun tabsExposeSelectionAndKeepOverviewLogsAndRankingsInTheirSegments() = render {
        val tabs = nodes().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
        assertEquals(3, tabs.size)
        assertEquals(1, tabs.count { it.config.getOrNull(SemanticsProperties.Selected) == true })
        assertTrue(hasText(label(R.string.settings_token_stats_total)))
        assertTrue(hasText(label(R.string.settings_token_stats_client_timing_note)))
        assertFalse(hasText("ranked-provider"))
        clickText(label(R.string.settings_token_stats_calls_tab))
        pump()
        assertTabSelected(R.string.settings_token_stats_calls_tab)
        assertFalse(hasText(label(R.string.settings_token_stats_total)))
        assertEquals(10, requestNodes().size)
        assertTrue(hasText("request-model-9"))
        assertFalse(hasText("request-model-10"))
        assertTrue(hasText(label(R.string.settings_token_stats_col_reasoning_effort)))
        assertTrue(hasText(label(R.string.settings_token_stats_col_cached_write)))
        assertTrue(hasText(label(R.string.settings_token_stats_output_rate)))
        clickText(label(R.string.common_next))
        pump()
        assertEquals(listOf(1), pages)
        assertEquals(2, requestNodes().size)
        assertTrue(hasText("request-model-10"))
        assertTrue(hasText("request-model-11"))
        assertTrue(controlWithText(label(R.string.common_next)).config.contains(SemanticsProperties.Disabled))
        clickText(label(R.string.settings_token_stats_analysis_tab))
        pump()
        assertTabSelected(R.string.settings_token_stats_analysis_tab)
        assertTrue(hasText("ranked-provider"))
        assertTrue(hasText("ranked-model"))
        assertFalse(hasText("request-model-11"))
    }

    @Test(timeout = 60_000)
    fun requestTypeAndStatusMenusSubmitTheirValuesAndClearTogether() = render {
        clickText(label(R.string.settings_token_stats_calls_tab))
        pump()
        clickText(label(R.string.settings_token_stats_filter_value,
            label(R.string.settings_token_stats_call_kind), label(R.string.settings_token_stats_call_kind_all)))
        pump()
        clickText(label(R.string.settings_token_stats_kind_compaction), popup = true)
        pump()
        assertEquals(listOf("compaction"), kinds)
        clickText(label(R.string.settings_token_stats_filter_value,
            label(R.string.settings_token_stats_call_status), label(R.string.settings_token_stats_call_status_all)))
        pump()
        clickText(label(R.string.settings_token_stats_status_cancelled), popup = true)
        pump()
        assertEquals(listOf("cancelled"), statuses)
        assertEquals("compaction", state.filterCallKind)
        assertEquals("cancelled", state.filterCallStatus)
        clickText(label(R.string.settings_token_stats_filter_clear))
        pump()
        assertEquals(1, clears)
        assertEquals(null, state.filterCallKind)
        assertEquals(null, state.filterCallStatus)
    }

    @Config(qualifiers = "zh-rCN-w900dp-h2000dp")
    @Test(timeout = 60_000)
    fun unknownTimingUsesADashAndCancellationOnlyBucketsAreAccessibleAsCancelled() = render {
        assertTrue(hasText("-"))
        val cancelled = label(R.string.settings_token_stats_status_cancelled)
        val cancelBucket = nodes().single { it.config.getOrNull(SemanticsProperties.StateDescription) == cancelled }
        val description = cancelBucket.config[SemanticsProperties.ContentDescription].single()
        assertTrue(description.contains(label(R.string.settings_token_stats_health_counts, 0, 0, 2).substringBefore(" · ")))
        assertTrue(description.contains("2"))
        assertNotNull(cancelBucket.config.getOrNull(SemanticsProperties.ContentDescription))
        assertTrue(hasText(label(R.string.settings_token_stats_health_counts, 0, 0, 2)))
        state = state.copy(trend = listOf(DayCallStats(20_000, 0, 0, 0, 0, 0, null, null)))
        pump()
        assertEquals(1, nodes().count {
            it.config.getOrNull(SemanticsProperties.StateDescription) == label(R.string.settings_token_stats_no_data)
        })
        assertEquals(0, nodes().count {
            it.config.getOrNull(SemanticsProperties.StateDescription) == label(R.string.settings_token_stats_status_success)
        })
    }

    @Test(timeout = 60_000)
    fun emptyAllPeriodKeepsTheChartBoundedAndExposesNoSuccessfulHealthBuckets() = render {
        state = state.copy(
            period = TokenStatsPeriod.ALL,
            summary = CallSummary(0, 0, 0, 0, 0, 0, null, null),
            trend = List(52) { DayCallStats(20_000 + it * 7L, 0, 0, 0, 0, 0, null, null) }
        )
        pump()
        assertTrue(hasText(label(R.string.settings_token_stats_week_window)))
        assertEquals(0, nodes().count {
            it.config.getOrNull(SemanticsProperties.StateDescription) == label(R.string.settings_token_stats_status_success)
        })
        assertEquals(52, nodes().count {
            it.config.getOrNull(SemanticsProperties.StateDescription) == label(R.string.settings_token_stats_no_data)
        })
    }

    private class StatsUi(
        val activity: ComponentActivity,
        private val view: ComposeView,
        private val advance: () -> Unit
    ) {
        var state by mutableStateOf(TokenStatsUiState(
            summary = CallSummary(12, 100, 200, 20, 0, 0, null, null),
            trend = listOf(DayCallStats(20_000, 0, 0, 0, 2, 0, null, null, cancelled = 2)),
            providers = listOf(ProviderCallStats("ranked-id", "ranked-provider", 2, 100, 200, 0, 0)),
            models = listOf(ModelCallStats("ranked-model", 2, 100, 200, 0, 0, null, null, 0)),
            providersTotal = 1, modelsTotal = 1, callsTotal = 12,
            recentCalls = calls(0),
            availableProviders = listOf("ranked-id" to "ranked-provider"),
            availableModels = listOf("ranked-model")
        ))
        val pages = mutableListOf<Int>()
        val kinds = mutableListOf<String?>()
        val statuses = mutableListOf<String?>()
        var clears = 0

        fun pump(count: Int = 16) = repeat(count) { advance() }
        fun label(resource: Int, vararg args: Any) = activity.getString(resource, *args)
        fun nodes(popup: Boolean = false): List<SemanticsNode> {
            val roots = if (popup) windowViews().mapNotNull(::findRoot).distinctBy { it.view }
                else listOf(requireNotNull(findRoot(view)))
            return roots.flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
        }
        private fun text(node: SemanticsNode, value: String) =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
        fun hasText(value: String) = nodes().any { text(it, value) } ||
            requireNotNull(findRoot(view)).semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).any { text(it, value) }
        fun controlWithText(value: String, popup: Boolean = false): SemanticsNode = nodes(popup).single {
            text(it, value) && it.config.contains(SemanticsActions.OnClick)
        }
        fun clickText(value: String, popup: Boolean = false) {
            val node = controlWithText(value, popup)
            assertFalse(node.config.contains(SemanticsProperties.Disabled))
            assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
        }
        fun assertTabSelected(resource: Int) {
            val tab = controlWithText(label(resource))
            assertEquals(Role.Tab, tab.config[SemanticsProperties.Role])
            assertEquals(true, tab.config[SemanticsProperties.Selected])
        }
        fun requestNodes() = nodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { value -> value.contains("request-model-") }
        }
        fun page(page: Int) {
            pages += page
            state = state.copy(callsPage = page, recentCalls = calls(page))
        }
        fun kind(kind: String?) {
            kinds += kind
            state = state.copy(filterCallKind = kind, filterRevision = state.filterRevision + 1, callsPage = 0)
        }
        fun status(status: String?) {
            statuses += status
            state = state.copy(filterCallStatus = status, filterRevision = state.filterRevision + 1, callsPage = 0)
        }
        fun clear() {
            clears++
            state = state.copy(filterCallKind = null, filterCallStatus = null, filterRevision = state.filterRevision + 1)
        }
    }

    private fun render(inspect: StatsUi.() -> Unit) = runTest(timeout = 45.seconds) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val looper = shadowOf(Looper.getMainLooper())
        var frameTime = 0L
        val ui = StatsUi(activity, view) {
            looper.idleFor(Duration.ofMillis(16))
            testScheduler.advanceTimeBy(16)
            Snapshot.sendApplyNotifications()
            runCurrent()
            frameTime += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(frameTime)
            runCurrent()
            Snapshot.sendApplyNotifications()
            view.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            (findRoot(view))?.measureAndLayoutForTest()
            windowViews().forEach { popup ->
                if (popup !== view.rootView) {
                    popup.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST))
                    popup.layout(0, 0, popup.measuredWidth, popup.measuredHeight)
                    findRoot(popup)?.measureAndLayoutForTest()
                }
            }
        }
        try {
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    AIEditorTheme(darkTheme = false) {
                        TokenStatsSection(
                            state = ui.state,
                            onSelectPeriod = { ui.state = ui.state.copy(period = it) },
                            onSelectPage = ui::page,
                            onSelectFilterCallKind = ui::kind,
                            onSelectFilterCallStatus = ui::status,
                            onClearFilters = ui::clear
                        )
                    }
                }
            }
            activity.setContentView(view)
            ui.pump()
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
        private fun calls(page: Int) = (page * 10 until minOf((page + 1) * 10, 12)).map {
            RecentCallRecord(LlmCallRecordEntity(
                id = it.toLong() + 1, model = "request-model-$it", createdAt = 1,
                outputTokens = 100, ttfbMillis = 100, durationMillis = 1100
            ), "request-provider")
        }
        private fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { index -> findRoot(view.getChildAt(index))?.let { return it } }
            return null
        }
        private fun windowViews(): List<View> {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val manager = type.getMethod("getInstance").invoke(null)
            val names = type.getMethod("getViewRootNames").invoke(manager) as Array<*>
            val getRoot = type.getMethod("getRootView", String::class.java)
            return names.mapNotNull { getRoot.invoke(manager, it as String) as? View }
        }
    }
}
